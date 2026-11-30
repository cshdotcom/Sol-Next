/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
 */

package ai.sol.next.core.agent

import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Normalized (`0..999`) bounding box of an on-screen UI element.
 */
data class UiBounds(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
    val centerX: Int get() = ((left + right) / 2).coerceIn(0, 999)
    val centerY: Int get() = ((top + bottom) / 2).coerceIn(0, 999)
    val area: Int get() = width * height
    val isValid: Boolean get() = right > left && bottom > top

    fun compactString(): String = "[$left,$top,$right,$bottom]"

    fun centerDistanceTo(other: UiBounds): Int =
        abs(centerX - other.centerX) + abs(centerY - other.centerY)
}

/**
 * First-class grounded UI element captured from live Android Accessibility / Shell / OCR.
 * Every element carries a deterministic 1-based [id] that matches BOTH:
 *  - the structured row-grouped text table (`#7 btn"搜索"[820,48,960,118]`)
 *  - the 1-to-1 Set-of-Mark numbered overlay drawn onto screenshots (`#7`)
 *  - the live `AccessibilityNodeInfo` handle + pixel `Rect` held on-device!
 */
data class UiElement(
    val id: Int,
    val role: String,
    val label: String,
    val hint: String = "",
    val value: String = "",
    val resourceId: String = "",
    val className: String = "",
    val bounds: UiBounds,
    val clickable: Boolean = false,
    val longClickable: Boolean = false,
    val editable: Boolean = false,
    val scrollable: Boolean = false,
    val checkable: Boolean = false,
    val checked: Boolean = false,
    val selected: Boolean = false,
    val focused: Boolean = false,
    val enabled: Boolean = true,
    val fromOcr: Boolean = false,
) {
    val isInteractive: Boolean
        get() = clickable || longClickable || editable || checkable || scrollable

    val displayName: String
        get() = label.ifBlank { hint }.ifBlank { value }.ifBlank { resourceId }

    fun stateSignature(): String = buildString {
        if (checkable) append(if (checked) "ON" else "OFF")
        if (selected) append("|SEL")
        if (focused) append("|FOC")
        if (!enabled) append("|DIS")
        if (editable && value.isNotBlank()) append("|V=").append(value.take(40))
    }

    fun fingerprintKey(): String {
        val base = resourceId.ifBlank { label.take(24) }.ifBlank { role }
        val gx = bounds.centerX / 40
        val gy = bounds.centerY / 40
        return "$role:$base@$gx,$gy"
    }

    fun formatCompactLine(): String = buildString {
        append('#').append(id).append(' ').append(role)
        val mainText = label.ifBlank { hint }.take(44)
        if (mainText.isNotBlank()) {
            append('"').append(mainText.replace('"', '\'')).append('"')
        }
        if (editable) {
            if (value.isNotBlank() && value != mainText) {
                append(" val=\"").append(value.take(36).replace('"', '\'')).append('"')
            }
            if (hint.isNotBlank() && hint != mainText) {
                append(" hint=\"").append(hint.take(24).replace('"', '\'')).append('"')
            }
            if (role != "input") append("[EDIT]")
        }
        if (checkable) append(if (checked) "[ON]" else "[OFF]")
        if (selected) append("[SEL]")
        if (focused) append("[FOCUSED]")
        if (!enabled) append("[DISABLED]")
        if (scrollable) append("[SCROLL]")
        if (longClickable && !clickable) append("[LONG]")
        if (fromOcr) append("[OCR]")
        append(bounds.compactString())
    }
}

/** Snapshot of the currently focused input editor on screen, if any. */
data class FocusedInputSnapshot(
    val elementId: Int? = null,
    val text: String = "",
    val hint: String = "",
    val isPassword: Boolean = false,
)

/** Structured result of any grounded OS action (`ui_click`, `ui_type`, `ui_scroll`, `ui_navigate`, `ui_tap_sequence`). */
data class GroundedActionResult(
    val ok: Boolean,
    val summary: String,
    val method: String = "",
    val escalatedToGesture: Boolean = false,
    val verifiedReadback: String = "",
    val scrollState: String = "", // "" | "MOVED" | "AT_EDGE"
    val tappedCoord: Pair<Int, Int>? = null,
)

/** Single normalized `(0..999)` tap inside a high-speed multi-tap burst (`ui_tap_sequence`). */
data class TapPoint(
    val xNorm: Int,
    val yNorm: Int,
    val label: String = "",
    val delayAfterMs: Long = 85L,
)

/**
 * Rich, row-grouped multimodal snapshot of the live screen state.
 */
data class UiSnapshot(
    val snapshotId: Long,
    val displayId: Int = 0,
    val mode: String = "main_display",
    val pkg: String = "",
    val activity: String = "",
    val widthPx: Int = 1080,
    val heightPx: Int = 2400,
    val elements: List<UiElement> = emptyList(),
    val focusedInput: FocusedInputSnapshot? = null,
    val scrollableIds: List<Int> = emptyList(),
    val imageBase64: String? = null,
    val imageMime: String = "image/webp",
    val ocrSummary: String = "",
    val qrCodes: List<String> = emptyList(),
    val captureMs: Long = 0L,
    val structuralHash: String = "",
    val rawNodeCount: Int = 0,
    val frameDHash: String = "",
) {
    val isLandscape: Boolean
        get() = widthPx > heightPx

    val nativeElementCount: Int
        get() = elements.count { !it.fromOcr }

    val interactiveCount: Int
        get() = elements.count { it.isInteractive && !it.fromOcr }

    val unlabeledInteractiveCount: Int
        get() = elements.count { it.isInteractive && it.label.isBlank() && it.hint.isBlank() }

    /**
     * True when the foreground screen is a Unity/Cocos/OpenGL game or pure visual canvas
     * (e.g., Dou Dizhu, chess/cards, landscape games, or zero-Accessibility SurfaceViews).
     * Drives HD landscape vision + `0..999` coordinate grid + multi-tap burst + zero false blacklists.
     */
    val isGameOrCanvas: Boolean
        get() {
            if (isGamePackage(pkg)) return true
            if (nativeElementCount == 0 && focusedInput == null) return true
            if (isLandscape && interactiveCount <= 2 && focusedInput == null) return true
            return false
        }

    /**
     * Detects half-native / half-WebView/Canvas screens (WeChat Mini-Programs, Taobao/Meituan H5, Flutter)
     * where native top/bottom chrome exposes 3..26 elements while the core content viewport (`y in 180..860`)
     * exposes < 2 meaningful native controls (ignoring giant blank container wrappers), signaling that fast
     * on-device OCR fusion should populate the viewport!
     */
    val hasSparseMidViewport: Boolean
        get() {
            if (focusedInput != null) return false
            val nativeElems = elements.filter { !it.fromOcr }
            if (nativeElems.size !in 3..26) return false
            val midCount = nativeElems.count { el ->
                el.bounds.centerY in 180..860 &&
                    el.bounds.area < 450_000 &&
                    (el.displayName.isNotBlank() || el.isInteractive)
            }
            return midCount < 2
        }

    /**
     * True when the Accessibility tree alone is insufficient and OCR / Set-of-Mark augmentation
     * will dramatically improve grounding accuracy.
     */
    val isSparseOrVisual: Boolean
        get() {
            if (elements.isEmpty()) return true
            if (isGameOrCanvas) return true
            if (hasSparseMidViewport) return true
            val lowPkg = pkg.lowercase(Locale.ROOT)
            if (VISUAL_HEAVY_PACKAGES.any { lowPkg.contains(it) }) return true
            if (lowPkg == "com.tencent.mm") {
                val lowAct = activity.lowercase(Locale.ROOT)
                if (WECHAT_VISUAL_ACTIVITIES.any { lowAct.contains(it) }) return true
                if (focusedInput == null && interactiveCount < 4) return true
            }
            if (focusedInput != null) return false
            if (interactiveCount < 3 && elements.size < 6) return true
            if (interactiveCount >= 4 && unlabeledInteractiveCount * 2 > interactiveCount) return true
            return false
        }

    fun elementById(id: Int): UiElement? = elements.firstOrNull { it.id == id }

    /**
     * Formats the screen into a compact, spatially row-grouped representation that keeps card titles,
     * prices, switches, and buttons together so the LLM never confuses which button belongs to which row.
     */
    fun formatForAgent(maxChars: Int = 3400): String {
        val shortAct = activity.substringAfterLast('.').take(36)
        val sb = StringBuilder(min(maxChars + 128, 3600))
        sb.append("SCREEN pkg=").append(pkg.ifBlank { "unknown" })
        if (shortAct.isNotBlank()) sb.append(" act=").append(shortAct)
        sb.append(' ').append(widthPx).append('x').append(heightPx)
            .append(" [").append(mode).append("] elems=").append(elements.size)
            .append(" interactive=").append(interactiveCount)
        if (isLandscape) sb.append(" [LANDSCAPE]")
        if (isGameOrCanvas) sb.append(" [GAME/CANVAS]")
        if (scrollableIds.isNotEmpty()) {
            sb.append(" scroll=").append(scrollableIds.take(4).joinToString(",") { "#$it" })
        }
        focusedInput?.let { fi ->
            sb.append("\nFOCUSED_INPUT")
            fi.elementId?.let { sb.append(" #").append(it) }
            sb.append(" text=\"").append(if (fi.isPassword) "***" else fi.text.take(64)).append('"')
            if (fi.hint.isNotBlank()) sb.append(" hint=\"").append(fi.hint.take(32)).append('"')
        }
        if (qrCodes.isNotEmpty()) {
            sb.append("\nQR: ").append(qrCodes.take(3).joinToString(" | "))
        }
        if (isGameOrCanvas && ocrSummary.isNotBlank()) {
            sb.append("\n[OCR] ").append(ocrSummary.take(900))
        }

        if (elements.isEmpty()) {
            if (!isGameOrCanvas && ocrSummary.isNotBlank()) {
                sb.append("\n[OCR]\n").append(ocrSummary.take(max(400, maxChars - sb.length)))
            } else if (isGameOrCanvas) {
                sb.append("\n(游戏/画布界面，已附带高清 x/y 0..999 坐标标尺图；多张选牌/连点请用 ui_tap_sequence 一次完成)")
            } else {
                sb.append("\n(无可见控件，请调用 ui_inspect 查看视觉画面)")
            }
            return sb.toString()
        }

        // Group elements into horizontal visual rows (elements whose vertical centers are within 28/1000 belong to the same row).
        // Sort by centerY band then left so sibling controls on the same row group cleanly even with varying heights,
        // and allow up to 6 items per row so 5-tab Chinese super-app BottomBars never awkwardly wrap!
        val sorted = elements.sortedWith(compareBy<UiElement> { it.bounds.centerY / 24 }.thenBy { it.bounds.left })
        val rows = ArrayList<MutableList<UiElement>>(32)
        for (el in sorted) {
            val targetRow = if (el.bounds.height <= 140) {
                rows.asReversed().take(2).firstOrNull { candidate ->
                    val anchor = candidate.first()
                    candidate.size < 6 &&
                        anchor.bounds.height <= 140 &&
                        abs(el.bounds.centerY - anchor.bounds.centerY) <= 28
                }
            } else {
                null
            }
            if (targetRow != null) {
                targetRow.add(el)
            } else {
                rows.add(mutableListOf(el))
            }
        }

        data class FormattedRow(
            val avgY: Int,
            val count: Int,
            val isTopBar: Boolean,
            val isBottomInteractive: Boolean,
            val hasHighSignal: Boolean,
            val line: String,
        )

        val formattedRows = rows.map { row ->
            row.sortBy { it.bounds.left }
            val avgY = row.sumOf { it.bounds.centerY } / row.size
            val line = if (row.size == 1) {
                row[0].formatCompactLine()
            } else {
                val band = when {
                    avgY <= 125 -> "TopBar"
                    avgY >= 875 -> "BottomBar"
                    else -> "Row@$avgY"
                }
                "$band: " + row.joinToString(" | ") { it.formatCompactLine() }
            }
            val hasInteractive = row.any { it.isInteractive || it.focused || it.checkable || it.selected }
            FormattedRow(
                avgY = avgY,
                count = row.size,
                isTopBar = avgY <= 135,
                isBottomInteractive = avgY >= 860 && hasInteractive,
                hasHighSignal = hasInteractive,
                line = line,
            )
        }

        val totalRowsLen = formattedRows.sumOf { it.line.length + 1 }
        if (sb.length + totalRowsLen <= maxChars) {
            for (r in formattedRows) {
                sb.append('\n').append(r.line)
            }
            return sb.toString()
        }

        // Dense screen budget preservation: reserve room for TopBar + BottomBar interactive controls
        // (e.g. 加入购物车 / 立即购买 / 发送 / 首页-我的 tabs) so long feeds never cut off critical bottom actions,
        // and prioritize interactive/stateful middle rows over passive text noise!
        val bottomReservedRows = formattedRows.filter { it.isBottomInteractive }
        val bottomReserveChars = bottomReservedRows.sumOf { it.line.length + 1 }
            .coerceAtMost(((maxChars - sb.length) * 3) / 10)
        val effectiveBottomRows = mutableListOf<FormattedRow>()
        var usedBottom = 0
        for (r in bottomReservedRows) {
            if (usedBottom + r.line.length + 1 <= bottomReserveChars) {
                effectiveBottomRows += r
                usedBottom += r.line.length + 1
            }
        }
        val bottomSet = effectiveBottomRows.toSet()
        val midCandidates = formattedRows.filter { it !in bottomSet }
        val omitNoteReserve = 24
        val midBudget = (maxChars - sb.length - usedBottom - omitNoteReserve).coerceAtLeast(120)

        // Pick middle rows in visual order: pass 1 includes TopBar & high-signal interactive rows;
        // pass 2 fills any remaining budget with passive text rows in top-to-bottom order.
        val chosen = BooleanArray(midCandidates.size)
        var usedMid = 0
        for (idx in midCandidates.indices) {
            val r = midCandidates[idx]
            if (r.isTopBar || r.hasHighSignal) {
                val cost = r.line.length + 1
                if (usedMid + cost <= midBudget) {
                    chosen[idx] = true
                    usedMid += cost
                }
            }
        }
        for (idx in midCandidates.indices) {
            if (chosen[idx]) continue
            val cost = midCandidates[idx].line.length + 1
            if (usedMid + cost <= midBudget) {
                chosen[idx] = true
                usedMid += cost
            }
        }

        var printedElemCount = 0
        for (idx in midCandidates.indices) {
            if (chosen[idx]) {
                sb.append('\n').append(midCandidates[idx].line)
                printedElemCount += midCandidates[idx].count
            }
        }
        val omitted = (elements.size - printedElemCount - effectiveBottomRows.sumOf { it.count }).coerceAtLeast(0)
        if (omitted > 0) {
            sb.append("\n…(+").append(omitted).append(" more)")
        }
        for (r in effectiveBottomRows) {
            sb.append('\n').append(r.line)
        }
        return sb.toString()
    }

    companion object {
        private val WECHAT_VISUAL_ACTIVITIES = listOf(
            "webview",
            "appbrand",
            "sns",
            "finder",
            "scanner",
            "luckymoney",
            "remittance",
            "gallery",
        )

        private val GAME_PACKAGES = listOf(
            "com.qqgame.hlddz",
            "com.qqgame.happymj",
            "com.qqgame",
            "doudizhu",
            "hlddz",
            "cn.jj",
            "jj.ddz",
            "poker",
            "mahjong",
            "majiang",
            "guandan",
            "com.tencent.jkchess",
            "com.tencent.tmgp",
            "com.tencent.lolm",
            "com.tencent.ig",
            "com.mihoyo",
            "com.netease.hyxd",
            "com.netease.dwrg",
            "com.netease.l10",
            "com.netease.yyslscn",
            "com.hypergryph",
            "com.lilithgame",
            "com.supercell",
            "com.riotgames",
            "com.garena",
            "com.happyelements",
            "com.wepie",
            "com.boyaa",
            "com.tuyoo",
            "com.zengame",
            "com.unity3d",
            "minigame",
            "solitaire",
            "pixeldungeon",
            "shatteredpixel",
            "droidfish",
            "a2048",
            "2048",
            "lichess",
            "chess",
            "sudoku",
            "minesweeper",
            "gesture.bench",
        )

        fun isGamePackage(pkg: String): Boolean {
            if (pkg.isBlank()) return false
            val low = pkg.lowercase(Locale.ROOT)
            return GAME_PACKAGES.any { low.contains(it) }
        }

        private val VISUAL_HEAVY_PACKAGES = listOf(
            "com.tencent.jkchess",
            "com.tencent.tmgp",
            "com.mihoyo",
            "com.ss.android.ugc.aweme",
            "com.smile.gifmaker",
            "com.autonavi.minimap",
            "com.baidu.BaiduMap",
            "com.tencent.map",
            "com.xingin.xhs",
            "tv.danmaku.bili",
            "com.android.camera",
            "com.sec.android.app.camera",
        )

        /**
         * Infers semantic labels for unlabeled icon buttons (`ImageButton`, `ImageView`, Compose icons)
         * from `viewIdResourceName`, class name, and canonical screen position.
         */
        fun inferIconLabel(
            resourceId: String,
            className: String,
            bounds: UiBounds,
        ): String {
            val rid = resourceId.substringAfterLast('/').lowercase(Locale.ROOT)
            if (rid.isNotBlank()) {
                for ((pattern, zh) in ICON_RES_PATTERNS) {
                    if (pattern.containsMatchIn(rid)) return zh
                }
            }
            val cls = className.substringAfterLast('.').lowercase(Locale.ROOT)
            if (cls.contains("checkbox") || cls.contains("switch") || cls.contains("toggle")) {
                return "开关"
            }
            if (cls.contains("edittext")) {
                return "输入框"
            }
            // Canonical positional inference for tiny unlabeled top-bar icons
            if (bounds.isValid && bounds.top <= 135 && bounds.width <= 160 && bounds.height <= 120) {
                if (bounds.left <= 90) return "返回/菜单图标"
                if (bounds.right >= 880) return "右上角功能图标"
            }
            return ""
        }

        fun inferRole(
            className: String,
            clickable: Boolean,
            editable: Boolean,
            checkable: Boolean,
            scrollable: Boolean,
            label: String,
            bounds: UiBounds,
        ): String {
            val cls = className.substringAfterLast('.').lowercase(Locale.ROOT)
            return when {
                editable || cls.contains("edittext") -> "input"
                cls.contains("switch") || cls.contains("toggle") -> "switch"
                cls.contains("checkbox") || cls.contains("radiobutton") || checkable -> "check"
                cls.contains("tab") || (clickable && bounds.top >= 860 && bounds.height <= 140) -> "tab"
                scrollable && !clickable -> "scroll"
                clickable && (cls.contains("image") || (label.isBlank() && bounds.width <= 180 && bounds.height <= 140)) -> "icon_btn"
                clickable && (cls.contains("button") || bounds.height <= 135) -> "btn"
                clickable -> "item"
                else -> "text"
            }
        }

        private val ICON_RES_PATTERNS: List<Pair<Regex, String>> = listOf(
            Regex("""(back|nav_up|navigate_up|arrow_left|return|goback)""") to "返回",
            Regex("""(search|query|magnifier|find)""") to "搜索",
            Regex("""(close|dismiss|cancel|clear_btn|iv_close|btn_close)""") to "关闭",
            Regex("""(clear|delete_text|clean)""") to "清空",
            Regex("""(more|overflow|menu|drawer|option)""") to "更多",
            Regex("""(add|plus|create|compose|new_chat|fab)""") to "添加",
            Regex("""(send|submit|post|publish)""") to "发送",
            Regex("""(share|forward)""") to "分享",
            Regex("""(fav|star|collect|bookmark)""") to "收藏",
            Regex("""(like|thumb|praise|heart)""") to "点赞",
            Regex("""(cart|bag|shopcar)""") to "购物车",
            Regex("""(delete|trash|remove)""") to "删除",
            Regex("""(edit|modify|pen)""") to "编辑",
            Regex("""(setting|gear|config|pref)""") to "设置",
            Regex("""(scan|qrcode|qr_code)""") to "扫一扫",
            Regex("""(voice|mic|audio|record)""") to "语音",
            Regex("""(camera|photo|capture|album|gallery)""") to "拍照",
            Regex("""(home|index|main_tab)""") to "首页",
            Regex("""(mine|profile|account|user_center|me_tab)""") to "我的",
            Regex("""(msg|message|chat|im_tab)""") to "消息",
            Regex("""(play|pause)""") to "播放",
            Regex("""(refresh|reload)""") to "刷新",
            Regex("""(filter|sort)""") to "筛选",
            Regex("""(call|phone|dial)""") to "拨号",
            Regex("""(location|gps|locate)""") to "定位",
            Regex("""(comment|reply|discuss)""") to "评论",
            Regex("""(order|bill|receipt)""") to "订单",
            Regex("""(coupon|voucher|redpacket)""") to "优惠券",
            Regex("""(keyboard|switch_kb)""") to "键盘",
            Regex("""(emoji|smiley|emoticon)""") to "表情",
            Regex("""(kefu|customer_service|support_chat)""") to "客服",
            Regex("""(buy|checkout)""") to "购买",
        )
    }
}
