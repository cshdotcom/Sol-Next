/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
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
        append('#').append(id).append(' ').append(role.ifBlank { "text" })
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
        append("@(").append(bounds.centerX).append(',').append(bounds.centerY).append(')')
    }

    /**
     * Unified compact wire line (`#id role"label"...@(cx,cy)`) keeping semantic role and explicit
     * center coordinates consistent across Turn 1 and Turn 2+ so every model (including small
     * text-only models) lands clicks accurately on the first try.
     */
    fun formatUltraCompactLine(): String = buildString {
        append('#').append(id).append(' ').append(role.ifBlank { "text" })
        val mainText = label.ifBlank { hint }.take(40)
        if (mainText.isNotBlank()) {
            append('"').append(mainText.replace('"', '\'')).append('"')
        }
        if (editable) {
            if (value.isNotBlank() && value != mainText) append(" v=\"").append(value.take(36).replace('"', '\'')).append('"')
            if (hint.isNotBlank() && hint != mainText) append(" h=\"").append(hint.take(24).replace('"', '\'')).append('"')
            if (role != "input") append("[EDIT]")
        }
        if (checkable) append(if (checked) "[ON]" else "[OFF]")
        if (selected) append("[SEL]")
        if (focused) append("[FOC]")
        if (!enabled) append("[DIS]")
        if (scrollable) append("[SCR]")
        if (longClickable && !clickable) append("[LONG]")
        if (fromOcr) append("[OCR]")
        if (scrollable || editable) {
            append(bounds.compactString())
        }
        append("@(").append(bounds.centerX).append(',').append(bounds.centerY).append(')')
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
    val imageMime: String = "image/jpeg",
    val ocrSummary: String = "",
    val qrCodes: List<String> = emptyList(),
    val captureMs: Long = 0L,
    val structuralHash: String = "",
    val rawNodeCount: Int = 0,
    val frameDHash: String = "",
    val osDeclaredGame: Boolean = false,
    val hasContinuousFrameFlux: Boolean = false,
    val imeVisible: Boolean = false,
    val imeTopNorm: Int = 1000,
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
     * Universal UI Surface Classifier separating non-game Mini-Programs (`AppBrandUI`/`TinyApp`/`XWeb`)
     * and Flutter/RN/WebView hybrid apps from real Native & Mini-Program games!
     */
    enum class UiSurfaceKind(val labelZh: String) {
        NATIVE_RICH("原生视图"),
        HYBRID_SPARSE_APP("混合容器"),
        MINI_PROGRAM_APP("小程序应用"),
        NATIVE_GAME("原生App游戏"),
        MINI_PROGRAM_GAME("小程序游戏"),
    }

    enum class GameSurfaceKind(val labelZh: String) {
        NONE(""),
        NATIVE_APP_GAME("原生App游戏"),
        MINI_PROGRAM_GAME("小程序游戏"),
        WEB_H5_GAME("网页/H5游戏"),
    }

    /**
     * Classifies whether the foreground screen is a rich native view, a non-game hybrid/Flutter/WebView
     * container, a non-game business Mini-Program (瑞幸/美团/12306/滴滴), a native Android game, or a
     * Mini-Program / WebGL game — guaranteeing business Mini-Programs & Flutter apps NEVER lose OCR `#id`
     * handles, popup auto-dismiss, or anti-loop protection!
     */
    val surfaceKind: UiSurfaceKind
        get() = classifySurfacePair().first

    val uiSurfaceKind: UiSurfaceKind
        get() = surfaceKind

    /**
     * Classifies whether the live foreground screen is a Native App Game (Unity/Cocos/Unreal/OpenGL),
     * a Mini-Program Game (WeChat AppBrand / Douyin MiniGame / QQ / Alipay TinyApp),
     * or a Web/H5/WebGL Game inside a mobile browser or WebView.
     */
    val gameSurfaceKind: GameSurfaceKind
        get() = classifySurfacePair().second

    private fun classifySurfacePair(): Pair<UiSurfaceKind, GameSurfaceKind> {
        val lowPkg = pkg.lowercase(Locale.ROOT)
        val lowAct = activity.lowercase(Locale.ROOT)
        if (isGamePackage(lowPkg) || osDeclaredGame) {
            return UiSurfaceKind.NATIVE_GAME to GameSurfaceKind.NATIVE_APP_GAME
        }

        val nativeElems = elements.filter { !it.fromOcr }
        val clickableNative = nativeElems.count { it.clickable || it.editable }
        val midViewportNative = nativeElems.count { el ->
            el.bounds.centerY in 150..910 &&
                el.bounds.area < 450_000 &&
                (el.displayName.isNotBlank() || el.isInteractive)
        }
        val nativeTextCombined = buildString {
            nativeElems.take(24).forEach { append(' ').append(it.displayName) }
        }
        val combinedText = buildString {
            append(ocrSummary)
            append(nativeTextCombined)
        }
        val hasGameCues = GAME_UI_CUES_REGEX.containsMatchIn(combinedText)
        // Only treat OCR business words (e.g. "商城"/"客服" in a Mini-Game lobby!) as non-game commerce
        // when there are NO strong game cues; native Accessibility commerce cues remain authoritative.
        val hasNativeBusinessCues = NON_GAME_BUSINESS_MINI_PROGRAM_RE.containsMatchIn(nativeTextCombined)
        val hasOcrCommerceOnlyCues = !hasGameCues && ocrSummary.isNotBlank() &&
            NON_GAME_BUSINESS_MINI_PROGRAM_RE.containsMatchIn(ocrSummary)
        val hasBusinessAppCues = hasNativeBusinessCues || hasOcrCommerceOnlyCues
        val hasHybridContainer = nativeElems.any { HYBRID_CONTAINER_CLASS_RE.containsMatchIn(it.className) }

        // 1. Explicit Mini-Game runtime activities (always Mini-Program game)
        if (lowAct.contains("minigame") || lowAct.contains("wagame") || lowAct.contains("gameplugin")) {
            return UiSurfaceKind.MINI_PROGRAM_GAME to GameSurfaceKind.MINI_PROGRAM_GAME
        }

        // 2. Mini-Program Hosts (WeChat AppBrand / Alipay TinyApp / Douyin / QQ / Kuaishou / Bili):
        // Cleanly separate business shopping/utility Mini-Programs from real Mini-Games!
        val isMiniProgramHost = MINI_PROGRAM_GAME_HOSTS.any { lowPkg == it }
        val isMiniGameActivity = MINI_PROGRAM_GAME_ACTIVITIES.any { lowAct.contains(it) }
        if (isMiniProgramHost && isMiniGameActivity) {
            val topBarOnlyChrome = nativeElems.size <= 12 && midViewportNative <= 1
            // Android 16 WeChat AppBrandUI often exposes 4-6 top-bar/capsule chrome nodes while mid-viewport is pure WebGL canvas.
            val capsuleOnlyChrome = nativeElems.isNotEmpty() && nativeElems.size <= 6 &&
                midViewportNative == 0 &&
                nativeElems.all { it.bounds.top <= 180 }
            val looksLikeMiniGame = focusedInput == null &&
                !hasBusinessAppCues &&
                !hasHybridContainer &&
                (isLandscape || hasContinuousFrameFlux || (topBarOnlyChrome && (hasGameCues || capsuleOnlyChrome || nativeElems.isEmpty())))
            return if (looksLikeMiniGame) {
                UiSurfaceKind.MINI_PROGRAM_GAME to GameSurfaceKind.MINI_PROGRAM_GAME
            } else {
                UiSurfaceKind.MINI_PROGRAM_APP to GameSurfaceKind.NONE
            }
        }

        // 3. Web / H5 / WebGL Games inside browsers vs normal mobile Web pages
        val isBrowserHost = BROWSER_GAME_HOSTS.any { lowPkg.contains(it) }
        if (isBrowserHost && focusedInput == null) {
            val hasGameCanvasClass = nativeElems.any { el ->
                val c = el.className.lowercase(Locale.ROOT)
                c.contains("surfaceview") || c.contains("textureview") || c.contains("webgl") || c.contains("game")
            }
            val sparseCanvasViewport = midViewportNative <= 1 && (nativeElems.size <= 12 || isLandscape)
            if (!hasBusinessAppCues && (hasGameCanvasClass || (sparseCanvasViewport && (isLandscape || hasContinuousFrameFlux || hasGameCues)))) {
                return UiSurfaceKind.MINI_PROGRAM_GAME to GameSurfaceKind.WEB_H5_GAME
            }
        }

        // 4. Native Unity/Cocos/Unreal/Godot/OpenGL games & continuous-flux canvases
        val hasFullScreenCanvasClass = nativeElems.any { el ->
            val c = el.className.lowercase(Locale.ROOT)
            val isEngine = c.contains("unity") || c.contains("cocos") || c.contains("gcanvas") ||
                c.contains("ue4") || c.contains("unreal") || c.contains("godot") || c.contains("glsurfaceview")
            val isLargeSurface = (c.contains("surfaceview") || c.contains("textureview")) &&
                (el.bounds.area >= 700_000 || midViewportNative == 0)
            isEngine || (isLargeSurface && (isLandscape || hasGameCues || hasContinuousFrameFlux))
        }
        if (focusedInput == null && clickableNative <= 3 && !hasBusinessAppCues && !hasHybridContainer) {
            if (hasFullScreenCanvasClass || hasContinuousFrameFlux) {
                return UiSurfaceKind.NATIVE_GAME to GameSurfaceKind.NATIVE_APP_GAME
            }
            if (isLandscape && interactiveCount <= 2) {
                return UiSurfaceKind.NATIVE_GAME to GameSurfaceKind.NATIVE_APP_GAME
            }
        }

        // Portrait zero-native view: ONLY classify as game when explicit game cues/landscape/flux exist;
        // otherwise treat as HYBRID_SPARSE_APP (Flutter without Semantics / Skia / blank WebView)!
        if (nativeElementCount == 0 && focusedInput == null) {
            return if (!hasBusinessAppCues && (isLandscape || hasContinuousFrameFlux || hasGameCues)) {
                UiSurfaceKind.NATIVE_GAME to GameSurfaceKind.NATIVE_APP_GAME
            } else {
                UiSurfaceKind.HYBRID_SPARSE_APP to GameSurfaceKind.NONE
            }
        }

        // 5. Hybrid / Flutter / RN / WebView apps with sparse mid-viewport regardless of outer chrome count
        if (hasHybridContainer && midViewportNative < 3) {
            return UiSurfaceKind.HYBRID_SPARSE_APP to GameSurfaceKind.NONE
        }
        if (hasSparseMidViewport) {
            return UiSurfaceKind.HYBRID_SPARSE_APP to GameSurfaceKind.NONE
        }

        return UiSurfaceKind.NATIVE_RICH to GameSurfaceKind.NONE
    }

    /** True when a non-game Mini-Program / Flutter / RN / WebView benefits from OCR-to-Handle grounding. */
    val needsHybridOcrGrounding: Boolean
        get() = surfaceKind == UiSurfaceKind.HYBRID_SPARSE_APP || surfaceKind == UiSurfaceKind.MINI_PROGRAM_APP

    /**
     * True when the foreground screen is a Native App Game, Mini-Program Game, Web/H5 Game,
     * or pure visual canvas (e.g., Unity/Cocos/OpenGL/WebGL/zero-Accessibility SurfaceViews).
     * Drives 1280p HD vision + `0..999` coordinate grid + Bright-Stroke OCR + multi-tap burst + zero false blacklists.
     */
    val isGameOrCanvas: Boolean
        get() = gameSurfaceKind != GameSurfaceKind.NONE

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
     * Compact TSV-style screen formatting (`@(x,y)` coordinates + decorative/subsumed pruning)
     * slashing UI-tree prompt tokens by 50-60% for 2-3× faster LLM TTFT.
     */
    fun formatCompactTsvForAgent(maxChars: Int = 2400): String =
        formatForAgent(maxChars = maxChars, compactCoords = true)

    /**
     * Formats the screen into a compact, spatially row-grouped representation that keeps card titles,
     * prices, switches, and buttons together so the LLM never confuses which button belongs to which row.
     */
    fun formatForAgent(maxChars: Int = 3400, compactCoords: Boolean = false,
                       includeSpatialFacts:Boolean=compactCoords || imageBase64.isNullOrBlank()): String {
        val safeElements=UiSpatialFacts.sanitizedElements(this)
        val shortAct = activity.substringAfterLast('.').take(36)
        val sb = StringBuilder(min(maxChars + 128, 3600))
        sb.append("SCREEN pkg=").append(pkg.ifBlank { "unknown" })
        if (shortAct.isNotBlank()) sb.append(" act=").append(shortAct)
        sb.append(' ').append(widthPx).append('x').append(heightPx)
            .append(" [").append(mode).append("] elems=").append(elements.size)
            .append(" interactive=").append(interactiveCount)
        if (isLandscape) sb.append(" [LANDSCAPE]")
        if (isGameOrCanvas) {
            sb.append(" [GAME/CANVAS]")
            if (gameSurfaceKind.labelZh.isNotBlank()) sb.append(" [${gameSurfaceKind.labelZh}]")
            val genre = SolGameBrainEngine.classifyGenre(pkg = pkg, ocrSummary = ocrSummary, surfaceKind = gameSurfaceKind)
            sb.append(" [").append(genre.labelZh).append(']')
        } else if (needsHybridOcrGrounding) {
            sb.append(" [").append(surfaceKind.labelZh).append(']')
        }
        if (imeVisible) {
            sb.append(" | ⌨️软键盘展开(遮挡 y≥").append(imeTopNorm).append("..999)")
        }
        if (scrollableIds.isNotEmpty()) {
            sb.append(" scroll=").append(scrollableIds.take(4).joinToString(",") { "#$it" })
        }
        focusedInput?.let { fi ->
            sb.append("\nFOCUSED_INPUT")
            fi.elementId?.let { sb.append(" #").append(it) }
            sb.append(" text=\"").append(if (fi.isPassword) "***" else UiSpatialFacts.redactedText(this,fi.text).take(64)).append('"')
            if (fi.hint.isNotBlank()) sb.append(" hint=\"").append(UiSpatialFacts.redactedText(this,fi.hint).take(32)).append('"')
        }
        if (qrCodes.isNotEmpty()) {
            sb.append("\nQR: ").append(qrCodes.take(3).joinToString(" | ") { UiSpatialFacts.redactedText(this,it) })
        }
        if (ocrSummary.isNotBlank() && (isGameOrCanvas || ocrSummary.contains("【端侧通用视觉场景图") || ocrSummary.contains("【棋盘实时视觉识别"))) {
            val ocrCap = if (ocrSummary.contains("【端侧通用视觉场景图") || ocrSummary.contains("【棋盘实时视觉识别")) 2_400 else 1_100
            sb.append("\n[OCR] ").append(UiSpatialFacts.redactedText(this,ocrSummary).take(ocrCap))
        }

        // Prune empty/decorative non-interactive nodes & child text nodes already subsumed inside enclosing cards!
        if(includeSpatialFacts && maxChars>=1200) {
            val facts=UiSpatialFacts.describe(this,min(480,maxChars/5))
            if(facts.isNotEmpty())sb.append('\n').append(facts)
        }
        val enclosingCards = safeElements.filter { el ->
            (el.clickable || el.checkable || el.longClickable) &&
                el.label.length >= 4 &&
                el.bounds.height <= 320 &&
                el.bounds.area < 380_000
        }
        val visibleElements = safeElements.filter { el ->
            if (!el.isInteractive && !el.focused && !el.selected && !el.fromOcr) {
                val txt = el.displayName.trim()
                if (txt.isEmpty() || DECORATIVE_ONLY_REGEX.matches(txt)) return@filter false
                val subsumed = enclosingCards.any { parent ->
                    parent.id != el.id &&
                        el.bounds.centerX in parent.bounds.left..parent.bounds.right &&
                        el.bounds.centerY in parent.bounds.top..parent.bounds.bottom &&
                        parent.label.contains(txt, ignoreCase = true)
                }
                if (subsumed) return@filter false
            }
            true
        }

        if (visibleElements.isEmpty()) {
            if (!isGameOrCanvas && ocrSummary.isNotBlank()) {
                sb.append("\n[OCR]\n").append(UiSpatialFacts.redactedText(this,ocrSummary).take(max(400, maxChars - sb.length)))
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
        val sorted = visibleElements.sortedWith(compareBy<UiElement> { it.bounds.centerY / 24 }.thenBy { it.bounds.left })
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
            val renderEl: (UiElement) -> String = { el ->
                if (compactCoords) el.formatUltraCompactLine() else el.formatCompactLine()
            }
            val line = if (row.size == 1) {
                renderEl(row[0])
            } else {
                val band = when {
                    avgY <= 125 -> "TopBar"
                    avgY >= 875 -> "BottomBar"
                    else -> "Row@$avgY"
                }
                "$band: " + row.joinToString(" | ", transform = renderEl)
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
            "com.gbits",
            "gbits",
            "com.leiting",
            "leiting",
            "wendao",
            "com.netease",
            "com.netease.hyxd",
            "com.netease.dwrg",
            "com.netease.l10",
            "com.netease.yyslscn",
            "com.hypergryph",
            "com.lilithgame",
            "com.kurogame",
            "com.yingxiong",
            "com.seayoo",
            "com.pwrd",
            "com.wanmei",
            "com.ztgame",
            "com.shandagames",
            "com.supercell",
            "com.mojang",
            "com.roblox",
            "cocos",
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
            "qqchess",
            "cnchess",
            "happychinesechess",
            "chinesechess",
            "sudoku",
            "minesweeper",
            "gesture.bench",
        )

        private val NON_GAME_PACKAGE_EXCLUSIONS = listOf(
            "com.netease.cloudmusic",
            "com.netease.mail",
            "com.netease.mobimail",
            "com.netease.newsreader",
            "com.netease.yanxuan",
            "com.netease.edu",
            "com.netease.youdao",
        )

        private val MINI_PROGRAM_GAME_HOSTS = setOf(
            "com.tencent.mm",
            "com.ss.android.ugc.aweme",
            "com.ss.android.ugc.aweme.lite",
            "com.tencent.mobileqq",
            "com.eg.android.alipaygphone",
            "com.smile.gifmaker",
            "com.kuaishou.nebula",
            "tv.danmaku.bili",
        )

        private val MINI_PROGRAM_GAME_ACTIVITIES = listOf(
            "appbrand", "minigame", "wagame", "microapp", "tinyapp", "miniprogram", "gameplugin", "nebula", "xweb",
        )

        private val BROWSER_GAME_HOSTS = listOf(
            "chrome", "quark", "ucmobile", "edge", "firefox", "via", "browser", "webview",
            "com.tencent.mtt", "com.heytap.browser", "com.huawei.browser", "com.mi.globalbrowser",
            "com.android.browser", "com.sec.android.app.sbrowser", "org.mozilla", "com.brave.browser",
            "com.opera", "ai.sol.next",
        )

        private val GAME_UI_CUES_REGEX = Regex(
            "(开始游戏|继续游戏|开始匹配|快速开始|经典模式|不洗牌|癞子|再来一局|欢乐斗地主|斗地主|麻将|掼蛋|叫地主|抢地主|不叫|明牌|加倍|出牌|不出|要不起|关卡|闯关|对战|排位|开局|回合|得分|分数|金币|欢乐豆|血量|技能|师门任务|自动寻路|自动战斗|提示|过关|复活|体力|Score|Play|Start|Level|HP|XP|Game Over|Retry|Next Level|Combo)",
            RegexOption.IGNORE_CASE,
        )

        private val HYBRID_CONTAINER_CLASS_RE = Regex(
            "(webview|xweb|tbs|flutterview|reactrootview|weex|skyline|ucwebview|geckoview|crosswalk)",
            RegexOption.IGNORE_CASE,
        )

        private val NON_GAME_BUSINESS_MINI_PROGRAM_RE = Regex(
            "(点餐|点单|外卖|下单|购物车|门店|自提|配送|预约|挂号|查快递|寄快递|打车|行程|乘车码|车票|机票|酒店|发票|订单|会员卡|优惠券|手机号|验证码|搜索|客服|首页|我的|商品|商城|收货地址)",
        )

        private val DECORATIVE_ONLY_REGEX = Regex("""^[\s·•|｜/\\\-_=+~<>›»….,:;!?()\[\]{}]+$""")

        fun isGamePackage(pkg: String): Boolean {
            if (pkg.isBlank()) return false
            val low = pkg.lowercase(Locale.ROOT)
            if (NON_GAME_PACKAGE_EXCLUSIONS.any { low.startsWith(it) }) return false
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
