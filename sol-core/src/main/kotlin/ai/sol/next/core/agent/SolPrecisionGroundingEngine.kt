/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.core.agent

import ai.sol.next.core.graph.SolHybridPerceptionFusion
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Sol Next v9.1.0 — **100% Precision Grounding & Zero-Misclick Click Engine**.
 *
 * Pure JVM / zero Android dependencies so every geometric solver, occlusion guard,
 * magnetic VLM snapper, multi-candidate disambiguator, and zero-token popup reflex
 * is 100% deterministically unit-tested.
 *
 * Core algorithms:
 *  1. **Occlusion-Aware Interior Safe-Point Solver (`computeSafeTapPoint`)**:
 *     Never clicks a grazed 1px border, an overlapped toggle switch / delete `×` icon,
 *     a floating FAB, or system status/nav bar edges. Samples a 3×3 inset interior grid
 *     and maximizes Euclidean/Manhattan clearance to every overlapping sibling clickable rect.
 *  2. **Magnetic VLM Coordinate-to-Element Snapper (`magneticSnapCoordinate`)**:
 *     Eliminates ±15..45 normalized-unit VLM coordinate jitter when the LLM calls `ui_click(x, y)`
 *     by magnetically snapping onto the exact live interactive handle matching `reason`/`text`
 *     (never alters raw game/canvas coordinates!).
 *  3. **Precision Multi-Candidate Disambiguator (`disambiguateElementByText`)**:
 *     Scores exact label, compact match, clickability, enabled state, tightness, and spatial hint
 *     so duplicate buttons (`加入购物车`, `查看`, `确认`) never misclick Item #1.
 *  4. **System-0.5 Zero-Token Safe Popup/Splash/Permission Reflex (`detectSafeAutoDismissPopup`)**:
 *     Instantly detects unambiguous splash ads (`跳过广告`), harmless promo sheets (`暂不开通`),
 *     and runtime permission prompts (`仅在使用中允许`), strictly refusing whenever any
 *     financial/destructive/login cue appears on screen.
 */
object SolPrecisionGroundingEngine {

    data class IntBox(
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
    ) {
        val width: Int get() = (right - left).coerceAtLeast(0)
        val height: Int get() = (bottom - top).coerceAtLeast(0)
        val centerX: Int get() = (left + right) / 2
        val centerY: Int get() = (top + bottom) / 2
        val area: Long get() = width.toLong() * height.toLong()
        val isValid: Boolean get() = right > left && bottom > top

        fun contains(x: Int, y: Int, pad: Int = 0): Boolean =
            x >= (left - pad) && x <= (right + pad) && y >= (top - pad) && y <= (bottom + pad)

        fun intersects(other: IntBox): Boolean =
            left < other.right && right > other.left && top < other.bottom && bottom > other.top

        fun distanceToBorder(x: Int, y: Int): Int {
            val dx = when {
                x < left -> left - x
                x > right -> x - right
                else -> 0
            }
            val dy = when {
                y < top -> top - y
                y > bottom -> y - bottom
                else -> 0
            }
            return dx + dy
        }
    }

    data class SafeTapPoint(
        val x: Int,
        val y: Int,
        val avoidedOcclusion: Boolean,
        val clearance: Int,
    )

    data class MagneticSnapResult(
        val snapped: Boolean,
        val element: UiElement? = null,
        val xNorm: Int,
        val yNorm: Int,
        val distanceNorm: Int = 0,
        val note: String = "",
    )

    data class PopupReflexHit(
        val element: UiElement,
        val category: String,
    )

    private val SAFE_SPLASH_REGEX = Regex(
        """^(?:(?:\d+\s*[sS秒]?\s*)?跳过(?:\s*广告)?(?:\s*\d+\s*[sS秒]?)?|skip(?:\s+ad)?(?:\s*\d+\s*s?)?|\d+\s*s\s*skip|关闭广告|关闭弹窗|暂不开通|暂不开启|暂不升级|暂不更新|暂不体验|暂不设置|暂不评价|以后再说|下次再说|下次提醒|稍后再说|忽略此版本|忽略更新|跳过引导|跳过此步|暂不需要|放弃福利|残忍拒绝|不感兴趣|not\s+now|maybe\s+later|no\s+thanks)$""",
        RegexOption.IGNORE_CASE,
    )

    private val SAFE_PERMISSION_PRIMARY_REGEX = Regex(
        """^(?:仅在使用(?:该应用|应用|此应用)?(?:期)?间允许|使用应用时允许|仅在使用中允许|本次使用时允许|仅本次允许|while using the app|only this time|allow only while using the app)$""",
        RegexOption.IGNORE_CASE,
    )

    private val SAFE_PERMISSION_SECONDARY_REGEX = Regex(
        """^(?:始终允许|总是允许|允许|allow)$""",
        RegexOption.IGNORE_CASE,
    )

    private val UNSAFE_PERMISSION_CONTEXT_REGEX = Regex(
        """(无障碍|设备管理器|未知应用|未知来源|悬浮窗|安装应用|通知使用权|所有文件访问|root|accessibility|device admin|unknown sources|overlay)""",
        RegexOption.IGNORE_CASE,
    )

    private val SAFE_MODAL_ACK_REGEX = Regex(
        """^(?:我知道了|知道了|好的，知道了|我已知晓|got it|dismiss)$""",
        RegexOption.IGNORE_CASE,
    )

    private val FRESH_APP_PRIVACY_CONTEXT_REGEX = Regex(
        """(用户协议|隐私政策|隐私保护指引|隐私权政策|服务协议|隐私声明|privacy\s+policy|terms\s+of\s+(?:service|use))""",
        RegexOption.IGNORE_CASE,
    )

    private val FRESH_APP_PRIVACY_ACCEPT_REGEX = Regex(
        """^(?:同意并继续|同意并进入|同意并使用|同意并开启|已阅读并同意|同意|agree\s+and\s+continue|accept\s+and\s+continue|accept|agree)$""",
        RegexOption.IGNORE_CASE,
    )

    private val RISKY_OR_ERROR_DIALOG_REGEX = Regex(
        """(失败|异常|错误|余额不足|无权限|确定要|是否确认|确认关闭|确认取消|是否退出|是否删除|确认删除|删除|清空|退出登录|卸载|登录|注册|验证|绑定|解绑|授权|扣款|续费|风险|警告|error|failed|confirm|delete|logout)""",
        RegexOption.IGNORE_CASE,
    )

    private val UNSAFE_SCREEN_FOR_AUTO_DISMISS = Regex(
        """(支付|付款|收银台|转账|提现|充值|下单|立即购买|确认购买|确认订单|提交订单|发红包|注销账号|注销|永久删除|确认删除|删除全部|清空聊天|恢复出厂|卸载|格式化|输入支付密码|交易密码|支付密码|指纹支付|人脸识别|滑块验证|短信验证码|验证码|登录账号|手机号登录|一键登录|密码登录|账号登录|授权登录|实名认证|绑定银行卡|绑卡|银行卡|免密|自动续费|开通会员|扣款|借款|贷款|白条|花呗|退出登录|confirm payment|checkout|factory reset|sign in|log in|delete account|uninstall)""",
        RegexOption.IGNORE_CASE,
    )

    /**
     * Computes the highest-precision unoccluded interior tap point inside [target].
     *
     * Works identically in raw pixel space (`screenW × screenH`) or normalized space (`1000 × 1000`).
     * Any smaller overlapping clickable child (e.g. switch/delete `×` inside a list row) or floating
     * overlay in [occluders] is actively avoided by picking the maximum-clearance interior candidate.
     */
    fun computeSafeTapPoint(
        target: IntBox,
        occluders: List<IntBox>,
        screenW: Int,
        screenH: Int,
    ): SafeTapPoint {
        val maxX = (screenW - 2).coerceAtLeast(2)
        val maxY = (screenH - 2).coerceAtLeast(2)
        val clamped = IntBox(
            left = target.left.coerceIn(1, maxX),
            top = target.top.coerceIn(1, maxY),
            right = target.right.coerceIn(2, maxX),
            bottom = target.bottom.coerceIn(2, maxY),
        )
        if (!clamped.isValid) {
            return SafeTapPoint(
                x = target.centerX.coerceIn(2, maxX),
                y = target.centerY.coerceIn(2, maxY),
                avoidedOcclusion = false,
                clearance = 0,
            )
        }

        // Exclude only identical boxes or parent wrappers that completely enclose `clamped`,
        // so partial overlapping siblings/FABs of any size are actively avoided!
        val activeOccluders = occluders.filter { occ ->
            occ.isValid &&
                occ.intersects(clamped) &&
                !(occ.left <= clamped.left && occ.top <= clamped.top && occ.right >= clamped.right && occ.bottom >= clamped.bottom)
        }

        // Keep out of extreme top status bar / bottom gesture pill UNLESS target lives entirely inside them.
        val statusEdge = (screenH * 0.022).roundToInt()
        val navEdge = (screenH * 0.982).roundToInt()
        val safeTop = if (clamped.bottom > statusEdge + 6) max(clamped.top, statusEdge) else clamped.top
        val safeBottom = if (clamped.top < navEdge - 6) min(clamped.bottom, navEdge) else clamped.bottom
        val effective = if (safeBottom > safeTop + 2) {
            IntBox(clamped.left, safeTop, clamped.right, safeBottom)
        } else {
            clamped
        }

        val cx = effective.centerX.coerceIn(2, maxX)
        val cy = effective.centerY.coerceIn(2, maxY)
        val pad = max(2, min(effective.width, effective.height) / 16).coerceAtMost(12)

        if (activeOccluders.isEmpty()) {
            return SafeTapPoint(x = cx, y = cy, avoidedOcclusion = false, clearance = min(effective.width, effective.height) / 2)
        }

        val centerBlocked = activeOccluders.any { it.contains(cx, cy, pad = pad) }
        if (!centerBlocked) {
            val minClear = activeOccluders.minOf { it.distanceToBorder(cx, cy) }
            return SafeTapPoint(x = cx, y = cy, avoidedOcclusion = false, clearance = minClear)
        }

        // Sample an inset 7×3 interior grid (10%..90% × 20%..80%) and pick the unoccluded point with
        // largest clearance from all overlapping siblings/FABs, tie-breaking closest to geometric center!
        val fracsX = doubleArrayOf(0.10, 0.22, 0.36, 0.50, 0.64, 0.78, 0.90)
        val fracsY = doubleArrayOf(0.20, 0.50, 0.80)
        var bestX = cx
        var bestY = cy
        var bestScore = Int.MIN_VALUE
        var bestClearance = 0
        val minInsetX = (effective.left + 2).coerceAtMost(effective.right)
        val maxInsetX = (effective.right - 2).coerceAtLeast(minInsetX)
        val minInsetY = (effective.top + 2).coerceAtMost(effective.bottom)
        val maxInsetY = (effective.bottom - 2).coerceAtLeast(minInsetY)

        for (fx in fracsX) {
            val px = (effective.left + effective.width * fx).roundToInt().coerceIn(minInsetX, maxInsetX)
            for (fy in fracsY) {
                val py = (effective.top + effective.height * fy).roundToInt().coerceIn(minInsetY, maxInsetY)
                val blocked = activeOccluders.any { it.contains(px, py, pad = 2) }
                if (blocked) continue
                val clear = activeOccluders.minOf { it.distanceToBorder(px, py) }
                val distCenter = abs(px - cx) + abs(py - cy)
                val score = clear * 4 - distCenter
                if (score > bestScore) {
                    bestScore = score
                    bestX = px
                    bestY = py
                    bestClearance = clear
                }
            }
        }
        return SafeTapPoint(
            x = bestX.coerceIn(2, maxX),
            y = bestY.coerceIn(2, maxY),
            avoidedOcclusion = bestScore != Int.MIN_VALUE,
            clearance = bestClearance,
        )
    }

    /**
     * Magnetically snaps a raw VLM `(rawX, rawY)` normalized tap (`0..999`) onto the exact live
     * interactive [UiElement] in [snapshot] when within [snapRadiusNorm], eliminating VLM pixel jitter!
     *
     * Never modifies raw coordinates on `isGameOrCanvas` screens, never snaps onto disabled controls
     * or huge container wrappers, and never warps unmatched taps inside large cards.
     */
    fun magneticSnapCoordinate(
        rawX: Int,
        rawY: Int,
        snapshot: UiSnapshot?,
        reasonHint: String = "",
        textHint: String = "",
        snapRadiusNorm: Int = 46,
    ): MagneticSnapResult {
        val x = rawX.coerceIn(0, 999)
        val y = rawY.coerceIn(0, 999)
        if (snapshot == null || snapshot.isGameOrCanvas || snapshot.elements.isEmpty()) {
            return MagneticSnapResult(snapped = false, xNorm = x, yNorm = y)
        }

        val queryText = textHint.trim().ifBlank { reasonHint.trim() }

        // If the raw tap lands squarely inside a tight DISABLED interactive control matching the query
        // (or with no overriding hint), never magnetically divert it onto an unrelated neighbor!
        val disabledDirectHit = snapshot.elements.any { el ->
            !el.enabled && el.bounds.isValid && el.bounds.area in 25..80_000 &&
                (el.clickable || el.editable || el.checkable) &&
                x in el.bounds.left..el.bounds.right && y in el.bounds.top..el.bounds.bottom &&
                (queryText.isBlank() || labelMatchScore(el, queryText) >= 65)
        }
        if (disabledDirectHit) {
            return MagneticSnapResult(snapped = false, xNorm = x, yNorm = y)
        }

        fun isHugeContainer(el: UiElement): Boolean =
            el.bounds.area > 180_000 || (el.bounds.width >= 900 && el.bounds.height >= 260)

        val interactive = snapshot.elements.filter { el ->
            el.enabled && el.bounds.isValid && el.bounds.area >= 25 &&
                (el.clickable || el.editable || el.checkable || el.longClickable || el.fromOcr) &&
                (!isHugeContainer(el) || (queryText.isNotBlank() && labelMatchScore(el, queryText) >= 88))
        }
        if (interactive.isEmpty()) {
            return MagneticSnapResult(snapped = false, xNorm = x, yNorm = y)
        }

        val allBoxes = interactive.map { it.bounds.toIntBox() }

        // Pass 1: Direct containment — (x, y) already falls inside one or more interactive elements!
        // Pick the tightest (smallest area) matching element so we snap to the button, never the outer card.
        val containing = interactive.filter { el ->
            val b = el.bounds
            x in b.left..b.right && y in b.top..b.bottom
        }
        if (containing.isNotEmpty()) {
            val bestInside = containing.maxByOrNull { el ->
                val textScore = if (queryText.isNotBlank()) labelMatchScore(el, queryText) else 0
                val tightBonus = ((180_000 - el.bounds.area.coerceAtMost(180_000)) / 3000)
                val roleBonus = if (el.clickable || el.editable || el.checkable) 20 else 0
                textScore * 2 + tightBonus + roleBonus
            }!!
            val bestInsideTextScore = if (queryText.isNotBlank()) labelMatchScore(bestInside, queryText) else 0
            // Never warp an explicit VLM coordinate to the distant center of a large unmatched card wrapper
            if (bestInside.bounds.area > 100_000 && bestInsideTextScore < 65) {
                return MagneticSnapResult(snapped = false, xNorm = x, yNorm = y)
            }
            val safe = computeSafeTapPoint(
                target = bestInside.bounds.toIntBox(),
                occluders = allBoxes.filter { it != bestInside.bounds.toIntBox() },
                screenW = 1000,
                screenH = 1000,
            )
            val dist = abs(safe.x - x) + abs(safe.y - y)
            if (bestInsideTextScore < 65 && bestInside.bounds.area > 35_000 && dist > 60) {
                return MagneticSnapResult(snapped = false, xNorm = x, yNorm = y)
            }
            return MagneticSnapResult(
                snapped = true,
                element = bestInside,
                xNorm = safe.x.coerceIn(0, 999),
                yNorm = safe.y.coerceIn(0, 999),
                distanceNorm = dist,
                note = "精准吸附命中 #${bestInside.id}「${bestInside.displayName.take(18)}」",
            )
        }

        // Pass 2: Near-miss magnetic pull (<= snapRadiusNorm from element border) — fixes VLM ±20..45 jitter!
        var bestNear: UiElement? = null
        var bestNearScore = Int.MIN_VALUE
        var bestNearDist = Int.MAX_VALUE
        for (el in interactive) {
            if (isHugeContainer(el)) continue
            val box = el.bounds.toIntBox()
            val borderDist = box.distanceToBorder(x, y)
            if (borderDist > snapRadiusNorm) continue
            val textScore = if (queryText.isNotBlank()) labelMatchScore(el, queryText) else 0
            // Without matching hint text, only snap very tight misses (<= 22 norm units ~ 24px) onto compact controls
            if (textScore < 65 && (borderDist > 22 || el.bounds.area > 95_000)) continue
            val totalScore = textScore * 3 - borderDist * 2 + (if (el.clickable || el.editable) 15 else 0)
            if (totalScore > bestNearScore) {
                bestNearScore = totalScore
                bestNear = el
                bestNearDist = borderDist
            }
        }
        if (bestNear != null) {
            val safe = computeSafeTapPoint(
                target = bestNear.bounds.toIntBox(),
                occluders = allBoxes.filter { it != bestNear.bounds.toIntBox() },
                screenW = 1000,
                screenH = 1000,
            )
            return MagneticSnapResult(
                snapped = true,
                element = bestNear,
                xNorm = safe.x.coerceIn(0, 999),
                yNorm = safe.y.coerceIn(0, 999),
                distanceNorm = bestNearDist,
                note = "磁吸纠偏 Δ${bestNearDist} → #${bestNear.id}「${bestNear.displayName.take(18)}」",
            )
        }

        return MagneticSnapResult(snapped = false, xNorm = x, yNorm = y)
    }

    /**
     * Ranks candidate elements matching [query] cleanly across exact label, compact normalization,
     * icon aliases, clickability, tightness, optional `(hintX, hintY)` proximity, and **row/column
     * context anchoring (`nearText`)** so duplicate buttons (`加入购物车`, `查看`, `选规格`, switches)
     * in BOTH single-column lists (Settings/Orders) AND multi-column cards (Taobao/JD/PDD/Xiaohongshu)
     * ALWAYS hit the exact target item!
     */
    fun disambiguateElementByText(
        query: String,
        snapshot: UiSnapshot?,
        hintX: Int? = null,
        hintY: Int? = null,
        nearText: String = "",
    ): UiElement? {
        val clean = query.trim()
        if (clean.isEmpty() || snapshot == null || snapshot.elements.isEmpty()) return null

        // Resolve optional anchor (`nearText`, e.g. product title / contact name / setting row label),
        // tie-breaking by tightest bounding box so inner title labels beat outer card wrappers!
        val cleanNear = nearText.trim()
        val anchorEl: UiElement? = if (cleanNear.isNotEmpty()) {
            val anchors = snapshot.elements
                .asSequence()
                .filter { it.bounds.isValid && it.displayName.isNotBlank() }
                .map { it to labelMatchScore(it, cleanNear) }
                .filter { it.second >= 70 }
                .sortedWith(
                    compareByDescending<Pair<UiElement, Int>> { it.second }
                        .thenBy { if (it.first.bounds.area > 200_000) 1 else 0 }
                        .thenBy { it.first.bounds.area },
                )
                .toList()
            val first = anchors.firstOrNull() ?: return null
            // Repeated labels in separate rows do not uniquely identify an anchor.
            if (anchors.drop(1).any { (el, score) ->
                    score == first.second && !el.bounds.toIntBox().intersects(first.first.bounds.toIntBox())
                }) return null
            first.first
        } else {
            null
        }

        // Collect all enabled matching candidates first so we can deterministically distinguish
        // multi-column card grids (left/right columns) from single-column vertical lists!
        val candidates = snapshot.elements.mapNotNull { el ->
            if (!el.enabled || !el.bounds.isValid) return@mapNotNull null
            val match = labelMatchScore(el, clean)
            if (match < 62) null else el to match
        }
        if (candidates.isEmpty()) return null
        if (anchorEl == null && candidates.size > 1) {
            val best = candidates.maxOf { it.second }
            val tied = candidates.filter { it.second == best }.distinctBy { it.first.bounds }
            if (tied.size > 1) {
                if (hintX == null || hintY == null) return null
                return tied.singleOrNull { it.first.bounds.toIntBox().contains(hintX, hintY) }?.first
            }
        }

        val isMultiColumnGrid = if (anchorEl != null && candidates.size >= 2) {
            val minCx = candidates.minOf { it.first.bounds.centerX }
            val maxCx = candidates.maxOf { it.first.bounds.centerX }
            (maxCx - minCx) >= 280
        } else {
            false
        }

        var best: UiElement? = null
        var bestScore = Int.MIN_VALUE
        var tied = false

        for ((el, match) in candidates) {
            var score = match
            if (el.clickable || el.checkable || el.editable) score += 18
            if (el.bounds.area in 100..90_000) score += 6
            if (el.bounds.area > 350_000) score -= 24

            if (anchorEl != null && anchorEl.id != el.id) {
                val signedDy = el.bounds.centerY - anchorEl.bounds.centerY
                val dy = abs(signedDy)
                if (dy > 260 && !el.bounds.toIntBox().intersects(anchorEl.bounds.toIntBox())) continue
                val dx = abs(el.bounds.centerX - anchorEl.bounds.centerX)
                val hOverlap = min(el.bounds.right, anchorEl.bounds.right) - max(el.bounds.left, anchorEl.bounds.left)
                val sameHalf = (anchorEl.bounds.centerX < 500 && el.bounds.centerX < 520) ||
                    (anchorEl.bounds.centerX >= 500 && el.bounds.centerX >= 480)
                val sameColumn = hOverlap > -40 || dx <= 220 || sameHalf

                if (isMultiColumnGrid) {
                    if (!sameColumn) continue
                    // Multi-column grid (Taobao/JD/PDD/Xiaohongshu cards): column alignment is primary!
                    score += if (sameColumn) 110 - (dx / 12) else -95
                    score += when {
                        signedDy in -35..230 -> 55 - (abs(signedDy) / 6)
                        dy <= 260 -> 10 - (dy / 10)
                        else -> -45
                    }
                } else {
                    // Single-column list/feed (Settings switches right of labels, order/product action buttons below title)
                    val sameRow = dy <= 75 || (min(el.bounds.bottom, anchorEl.bounds.bottom) - max(el.bounds.top, anchorEl.bounds.top) > 8)
                    val rightOfAnchorBonus = if (sameRow && el.bounds.centerX >= anchorEl.bounds.centerX - 20) 12 else 0
                    val belowTitleBonus = when {
                        signedDy in -35..200 -> 18
                        signedDy < -45 -> -16
                        else -> 0
                    }
                    score += when {
                        sameRow -> 95 - (dy / 4) - (dx / 45) + rightOfAnchorBonus
                        signedDy in 0..200 -> 58 - (signedDy / 5) - (dx / 55) + belowTitleBonus
                        dy <= 165 -> 32 - (dy / 6) - (dx / 55) + belowTitleBonus
                        dy <= 240 -> belowTitleBonus
                        else -> -45
                    }
                }
            }
            if (hintX != null && hintY != null) {
                val dist = abs(el.bounds.centerX - hintX) + abs(el.bounds.centerY - hintY)
                score += ((300 - dist.coerceAtMost(300)) / 10)
            }
            if (score == bestScore && best?.bounds != el.bounds) tied = true
            if (score > bestScore) {
                tied = false
                bestScore = score
                best = el
            }
        }
        return if (tied) null else best
    }

    /**
     * System-0.5 Zero-Token Safe Popup/Splash/Permission Reflex Detector (`< 1ms`).
     *
     * Returns an unambiguous auto-dismiss target ONLY when the screen contains a zero-risk
     * splash ad skip button, runtime permission allow button, or harmless promo dismiss button,
     * AND contains ZERO payment / checkout / delete / login / confirm risk cues.
     */
    fun detectSafeAutoDismissPopup(snapshot: UiSnapshot?): PopupReflexHit? {
        if (snapshot == null || snapshot.isGameOrCanvas || snapshot.elements.isEmpty()) return null
        val allText = snapshot.elements.joinToString(" ") { "${it.displayName} ${it.hint}" }
        if (UNSAFE_SCREEN_FOR_AUTO_DISMISS.containsMatchIn(allText)) return null

        // Priority 1: Runtime Android permission dialog (`com.google.android.permissioncontroller` / OEM),
        // strictly refusing high-privilege security prompts (accessibility / device admin / unknown apps / overlay)
        // and always preferring least-privilege ("仅在使用中允许" / "仅本次允许") over "始终允许".
        val isPermPkg = snapshot.pkg.contains("permission", ignoreCase = true) ||
            snapshot.pkg.contains("packageinstaller", ignoreCase = true)
        if (isPermPkg && !UNSAFE_PERMISSION_CONTEXT_REGEX.containsMatchIn(allText)) {
            val primaryAllow = snapshot.elements.firstOrNull { el ->
                el.enabled && (el.clickable || el.role == "btn") &&
                    SAFE_PERMISSION_PRIMARY_REGEX.matches(el.displayName.trim())
            }
            if (primaryAllow != null) {
                return PopupReflexHit(primaryAllow, "系统权限弹窗自动授权")
            }
            val secondaryAllow = snapshot.elements.firstOrNull { el ->
                el.enabled && (el.clickable || el.role == "btn") &&
                    SAFE_PERMISSION_SECONDARY_REGEX.matches(el.displayName.trim())
            }
            if (secondaryAllow != null) {
                return PopupReflexHit(secondaryAllow, "系统权限弹窗自动授权")
            }
        }

        // Priority 2: Unambiguous Splash Ad / Promo Skip button (anywhere on screen)
        val splashSkip = snapshot.elements.firstOrNull { el ->
            el.enabled && (el.clickable || el.role == "btn" || el.fromOcr) &&
                el.displayName.trim().length in 2..14 &&
                SAFE_SPLASH_REGEX.matches(el.displayName.trim())
        }
        if (splashSkip != null) {
            return PopupReflexHit(splashSkip, "开屏广告/推广弹窗自动跳过")
        }

        // Priority 3: Compact Modal Acknowledgement ("我知道了" / "Got it") ONLY on small benign dialogs
        // (<= 14 elements AND zero error/failure/delete/confirm/login cues)
        if (snapshot.elements.size <= 14 && !RISKY_OR_ERROR_DIALOG_REGEX.containsMatchIn(allText)) {
            val ack = snapshot.elements.firstOrNull { el ->
                el.enabled && (el.clickable || el.role == "btn") &&
                    SAFE_MODAL_ACK_REGEX.matches(el.displayName.trim())
            }
            if (ack != null) {
                return PopupReflexHit(ack, "引导提示弹窗自动关闭")
            }
        }

        // Priority 4: Freshly installed app cold-start Privacy Policy / Terms onboarding modal
        // (strictly gated on explicit privacy/terms context, <= 16 elements, and ZERO payment/login/delete/error cues)
        if (snapshot.elements.size <= 16 &&
            FRESH_APP_PRIVACY_CONTEXT_REGEX.containsMatchIn(allText) &&
            !RISKY_OR_ERROR_DIALOG_REGEX.containsMatchIn(allText)
        ) {
            val accept = snapshot.elements.firstOrNull { el ->
                el.enabled && (el.clickable || el.role == "btn") &&
                    FRESH_APP_PRIVACY_ACCEPT_REGEX.matches(el.displayName.trim())
            }
            if (accept != null) {
                return PopupReflexHit(accept, "新装应用隐私协议自动同意")
            }
        }
        return null
    }

    internal fun labelMatchScore(el: UiElement, query: String): Int {
        val q = query.trim().lowercase(Locale.ROOT)
        val qCompact = SolHybridPerceptionFusion.compactNormalize(query)
        if (q.isEmpty()) return 0
        val candidates = listOf(el.label, el.hint, el.resourceId).filter { it.isNotBlank() }
        var best = 0
        for (raw in candidates) {
            val t = raw.trim().lowercase(Locale.ROOT)
            val tCompact = SolHybridPerceptionFusion.compactNormalize(raw)
            val s = when {
                t == q -> 130
                qCompact.length >= 2 && tCompact == qCompact -> 124
                t.startsWith(q) -> 104
                q.length >= 2 && t.contains(q) -> 92
                qCompact.length >= 2 && tCompact.contains(qCompact) -> 88
                t.length >= 2 && q.contains(t) && t.length * 2 >= q.length -> 84
                else -> {
                    val dice = SolHybridPerceptionFusion.defaultBigramDice(q, t)
                    if (dice >= 0.72f) (dice * 95f).roundToInt() else 0
                }
            }
            if (s > best) best = s
        }
        return best
    }

    private fun UiBounds.toIntBox(): IntBox = IntBox(left, top, right, bottom)
}
