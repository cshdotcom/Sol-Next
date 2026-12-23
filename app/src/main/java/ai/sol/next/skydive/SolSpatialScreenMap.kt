/*
 * Copyright (c) 2026 codex go — Sol Next / codex go Project
 */

package ai.sol.next.skydive

import ai.sol.next.os.SolA11yImeInjector
import ai.sol.next.vision.OcrBox
import ai.sol.next.vision.SolVisionEngine
import android.graphics.Bitmap
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Dual-Sensor Real-Time Spatial Screen Perceiver (`SolSpatialScreenMap`).
 *
 * Synthesizes a compact, token-efficient 2D normalized (`0..1000 × 0..1000`) spatial coordinate map
 * from:
 * 1. Live Accessibility UI Tree (clickable/editable/checkable/scrollable/text elements + state), and
 * 2. Auto-triggered On-Device MLKit OCR Spatial Fusion (`SolVisionEngine.analyzeOcrBoxes`) whenever
 *    the tree is sparse, inside a WebView/Flutter/Game/Canvas, or visual inspection is requested.
 *
 * This allows pure-text reasoning models (such as DeepSeek and `codex go`'s built-in fast model) to
 * perceive screens, click/drag with pixel precision, and draw exact Skydive red circles & floating
 * callout captions — matching multimodal Skydive responsiveness at ~700ms per step.
 */
object SolSpatialScreenMap {

    private const val TREE_LIMIT = 512
    private const val PROMPT_ELEMENT_LIMIT = 88
    private const val PROMPT_EDGE_QUOTA = 14

    // Keep the existing OCR labels (O1, O2, …) while giving every visual target a
    // numeric selector disjoint from accessibility/shell IDs, even after compaction.
    internal fun numericId(id: String): Int? {
        if (!id.startsWith('O')) return id.toIntOrNull()?.takeIf { it > 0 }
        val ordinal = id.substring(1).toIntOrNull()?.takeIf { it in 1..Int.MAX_VALUE - TREE_LIMIT }
        return ordinal?.plus(TREE_LIMIT)
    }

    enum class Source { UI_TREE, OCR_VISUAL }

    data class SpatialElement(
        val id: String,
        val text: String,
        val role: String,
        val cx: Int,
        val cy: Int,
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
        val clickable: Boolean,
        val editable: Boolean,
        val scrollable: Boolean,
        val checked: Boolean?,
        val focused: Boolean,
        val source: Source,
    ) {
        val elementId = numericId(id)
        val centerX get() = (left + right) / 2
        val centerY get() = (top + bottom) / 2

        internal val promptId: String get() = if (source == Source.OCR_VISUAL && id.startsWith('O')) {
            "[$elementId] [$id]"
        } else "[$id]"
    }

    data class Snapshot(
        val packageName: String,
        val screenWidth: Int,
        val screenHeight: Int,
        val elements: List<SpatialElement>,
        val hasWebView: Boolean,
        val keyboardVisible: Boolean,
        val interactiveCount: Int,
        val sparse: Boolean,
        val layoutHash: Long,
        val promptText: String,
        val zoomed: Boolean = false,
    )

    /** Local OCR uses 0..999 within the crop. Actions always use the full display. */
    internal data class ZoomRegion(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        fun describe(boxes: List<OcrBox>): String = buildString {
            appendLine("ZOOM [$left,$top,$right,$bottom] OCR (full-screen coordinates)")
            for (box in boxes.take(16)) {
                val label = box.text.trim().replace('\n', ' ').replace('\r', ' ').take(56)
                if (label.isBlank()) continue
                fun map(value: Int, start: Int, end: Int) =
                    start + (value.coerceIn(0, 999) * (end - start) + 499) / 999
                appendLine("\"$label\" @(${map(box.xNorm, left, right)},${map(box.yNorm, top, bottom)})")
            }
        }
    }

    /** Collects a normalized spatial snapshot from an Accessibility root node (main thread safe). */
    fun fromAccessibilityRoot(
        root: AccessibilityNodeInfo?,
        packageName: String,
        screenBounds: Rect,
        keyboardVisible: Boolean,
        ocrBoxes: List<OcrBox> = emptyList(),
        previousIdsByHash: Set<String> = emptySet(),
    ): Snapshot {
        val w = screenBounds.width().coerceAtLeast(1)
        val h = screenBounds.height().coerceAtLeast(1)
        val raw = ArrayList<SpatialElement>(64)
        var hasWebView = false
        var serial = 0

        if (root != null) {
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            queue.add(root)
            var visited = 0
            val rect = Rect()
            while (queue.isNotEmpty() && visited < 650 && raw.size < TREE_LIMIT) {
                val node = queue.removeFirst()
                visited++
                try {
                    val cls = node.className?.toString().orEmpty()
                    if ("WebView" in cls || "FlutterView" in cls || "SurfaceView" in cls ||
                        "TextureView" in cls || "UnityPlayer" in cls || "Cocos2dx" in cls
                    ) {
                        hasWebView = true
                    }
                    val visible = node.isVisibleToUser
                    if (!visible && node !== root) continue
                    if (visible) {
                        node.getBoundsInScreen(rect)
                        val clippedLeft = rect.left.coerceIn(0, w)
                        val clippedTop = rect.top.coerceIn(0, h)
                        val clippedRight = rect.right.coerceIn(0, w)
                        val clippedBottom = rect.bottom.coerceIn(0, h)
                        val bw = clippedRight - clippedLeft
                        val bh = clippedBottom - clippedTop
                        if (bw >= 8 && bh >= 8) {
                            val sensitive = node.isPassword || SolA11yImeInjector.isSensitiveInputType(node.inputType)
                            val label = when {
                                sensitive -> "[密码输入框·已保护]"
                                else -> listOfNotNull(
                                    node.text?.toString()?.trim()?.takeIf { it.isNotEmpty() },
                                    node.contentDescription?.toString()?.trim()?.takeIf { it.isNotEmpty() },
                                    node.hintText?.toString()?.trim()?.takeIf { it.isNotEmpty() },
                                ).distinct().joinToString(" · ").replace('\n', ' ').take(64)
                            }
                            val clickable = node.isClickable && node.isEnabled
                            val editable = node.isEditable && node.isEnabled && !sensitive
                            val scrollable = node.isScrollable
                            val checkable = node.isCheckable
                            if (label.isNotEmpty() || clickable || editable || checkable) {
                                val nLeft = (clippedLeft * 1000f / w).roundToInt().coerceIn(0, 1000)
                                val nTop = (clippedTop * 1000f / h).roundToInt().coerceIn(0, 1000)
                                val nRight = (clippedRight * 1000f / w).roundToInt().coerceIn(0, 1000)
                                val nBottom = (clippedBottom * 1000f / h).roundToInt().coerceIn(0, 1000)
                                val cx = ((nLeft + nRight) / 2).coerceIn(0, 1000)
                                val cy = ((nTop + nBottom) / 2).coerceIn(0, 1000)
                                val role = when {
                                    sensitive -> "pwd"
                                    editable -> "edit"
                                    checkable -> "toggle"
                                    clickable -> "btn"
                                    scrollable -> "scroll"
                                    else -> "text"
                                }
                                if (label.isNotEmpty() || role != "text") {
                                    raw.add(
                                        SpatialElement(
                                            id = (++serial).toString(),
                                            text = label.ifEmpty { cls.substringAfterLast('.').take(20) },
                                            role = role,
                                            cx = cx,
                                            cy = cy,
                                            left = nLeft,
                                            top = nTop,
                                            right = nRight,
                                            bottom = nBottom,
                                            clickable = clickable,
                                            editable = editable,
                                            scrollable = scrollable,
                                            checked = if (checkable) node.isChecked else null,
                                            focused = node.isFocused,
                                            source = Source.UI_TREE,
                                        ),
                                    )
                                }
                            }
                        }
                    }
                    val childCount = node.childCount
                    for (i in 0 until childCount) {
                        node.getChild(i)?.let(queue::addLast)
                    }
                } finally {
                    if (node !== root) {
                        runCatching { node.recycle() }
                    }
                }
            }
            while (queue.isNotEmpty()) {
                val leftover = queue.removeFirst()
                if (leftover !== root) runCatching { leftover.recycle() }
            }
        }

        val compacted = compactElements(raw)
        val fused = fuseOcrBoxes(compacted, ocrBoxes)
        return buildSnapshot(
            packageName = packageName,
            screenWidth = w,
            screenHeight = h,
            elements = fused,
            hasWebView = hasWebView,
            keyboardVisible = keyboardVisible,
            previousSignatures = previousIdsByHash,
        )
    }

    private val GENERIC_CLASS_NAMES = setOf(
        "View", "ViewGroup", "FrameLayout", "LinearLayout", "RelativeLayout",
        "ConstraintLayout", "CardView", "ImageView", "ImageButton", "Button",
    )

    /**
     * Parses `SolBgShellService.dumpUiTreeTsv` lines (`label\tl\tt\tr\tb\tflags[\tresId]`) into
     * a compacted [Snapshot] when AccessibilityService is not active on a Virtual Display.
     */
    fun fromShellUiTreeTsv(
        tsv: String,
        packageName: String,
        screenWidth: Int,
        screenHeight: Int,
        previousSignatures: Set<String> = emptySet(),
    ): Snapshot {
        val w = screenWidth.coerceAtLeast(1)
        val h = screenHeight.coerceAtLeast(1)
        val raw = ArrayList<SpatialElement>(64)
        var serial = 0
        var shellPackage = packageName
        var webView = false
        if (tsv.isNotBlank()) {
            for (line in tsv.lineSequence()) {
                if (raw.size >= TREE_LIMIT) break
                val cols = line.split('\t')
                if (line.startsWith("#PKG=")) {
                    shellPackage = line.removePrefix("#PKG=").trim().ifBlank { packageName }
                    continue
                }
                if (cols.size >= 16) {
                    val item = ai.sol.next.bg.SkydiveVirtualCore.parseShellItem(cols, w, h, serial + 1) ?: continue
                    webView = webView || item.isWebView
                    raw += SpatialElement(
                        id = (++serial).toString(), text = item.label.ifBlank { item.hint }.take(64),
                        role = when (item.role) { "input" -> "edit"; "list" -> "scroll"; "txt" -> "text"; else -> item.role },
                        cx = item.nx, cy = item.ny, left = item.nl, top = item.nt, right = item.nr, bottom = item.nb,
                        clickable = item.clickable, editable = item.editable, scrollable = item.scrollable,
                        checked = item.checked.takeIf { item.checkable }, focused = item.focused, source = Source.UI_TREE,
                    )
                    continue
                }
                if (cols.size < 6) continue
                val label = cols[0].trim().replace('\n', ' ').take(64)
                val l = cols[1].toIntOrNull()?.coerceIn(0, w) ?: continue
                val t = cols[2].toIntOrNull()?.coerceIn(0, h) ?: continue
                val r = cols[3].toIntOrNull()?.coerceIn(l, w) ?: continue
                val b = cols[4].toIntOrNull()?.coerceIn(t, h) ?: continue
                val flags = cols[5]
                if (r - l < 8 || b - t < 8) continue
                val editable = flags.contains('E')
                val clickable = flags.contains('C')
                val checkable = flags.contains('K')
                val checked = if (checkable) flags.contains('V') else null
                val scrollable = flags.contains('S')
                val focused = flags.contains('F')
                val role = when {
                    editable -> "edit"
                    checkable -> "toggle"
                    clickable -> "btn"
                    scrollable -> "scroll"
                    else -> "text"
                }
                if (label.isEmpty() && role == "text") continue
                val nLeft = (l * 1000f / w).roundToInt().coerceIn(0, 1000)
                val nTop = (t * 1000f / h).roundToInt().coerceIn(0, 1000)
                val nRight = (r * 1000f / w).roundToInt().coerceIn(0, 1000)
                val nBottom = (b * 1000f / h).roundToInt().coerceIn(0, 1000)
                raw.add(
                    SpatialElement(
                        id = (++serial).toString(),
                        text = label.ifEmpty { cols.getOrNull(6).orEmpty().take(24) },
                        role = role,
                        cx = ((nLeft + nRight) / 2).coerceIn(0, 1000),
                        cy = ((nTop + nBottom) / 2).coerceIn(0, 1000),
                        left = nLeft,
                        top = nTop,
                        right = nRight,
                        bottom = nBottom,
                        clickable = clickable,
                        editable = editable,
                        scrollable = scrollable,
                        checked = checked,
                        focused = focused,
                        source = Source.UI_TREE,
                    ),
                )
            }
        }
        val compacted = compactElements(raw)
        return buildSnapshot(
            packageName = shellPackage,
            screenWidth = w,
            screenHeight = h,
            elements = compacted,
            hasWebView = webView,
            keyboardVisible = false,
            previousSignatures = previousSignatures,
        )
    }

    /** Hoists child labels onto generic clickable wrappers and removes duplicate overlapping elements. */
    fun compactElements(raw: List<SpatialElement>): List<SpatialElement> {
        if (raw.isEmpty()) return emptyList()
        val consumed = HashSet<Int>()
        val hoisted = ArrayList<SpatialElement>(raw.size)
        for (i in raw.indices) {
            val el = raw[i]
            val genericLabel = el.text.isBlank() || el.text in GENERIC_CLASS_NAMES
            if ((el.clickable || el.checked != null) && !el.editable && genericLabel) {
                val area = (el.right - el.left).coerceAtLeast(1) * (el.bottom - el.top).coerceAtLeast(1)
                if (area <= 320_000) {
                    val parts = ArrayList<String>(3)
                    for (j in raw.indices) {
                        if (i == j || j in consumed) continue
                        val child = raw[j]
                        if (child.clickable || child.editable || child.checked != null || child.role == "pwd") continue
                        if (child.text.isBlank() || child.text in GENERIC_CLASS_NAMES) continue
                        val inside = child.left >= el.left - 8 && child.top >= el.top - 8 &&
                            child.right <= el.right + 8 && child.bottom <= el.bottom + 8
                        if (inside) {
                            if (parts.size < 3 && child.text !in parts) parts += child.text
                            consumed += j
                        }
                    }
                    if (parts.isNotEmpty()) {
                        hoisted += el.copy(text = parts.joinToString(" · ").take(64))
                        continue
                    }
                }
            }
            hoisted += el
        }
        val out = ArrayList<SpatialElement>(hoisted.size)
        for (i in hoisted.indices) {
            if (i in consumed) continue
            val el = hoisted[i]
            val dup = out.any { prev ->
                abs(prev.cx - el.cx) <= 18 && abs(prev.cy - el.cy) <= 18 &&
                    prev.text.equals(el.text, ignoreCase = true) &&
                    prev.editable == el.editable && (prev.role == "pwd") == (el.role == "pwd") &&
                    (prev.clickable || !el.clickable)
            }
            if (!dup) out += el
        }
        return out
    }

    /** Pure JVM spatial fusion merging on-device OCR boxes with Accessibility tree nodes without duplication. */
    fun fuseOcrBoxes(
        treeElements: List<SpatialElement>,
        ocrBoxes: List<OcrBox>,
    ): List<SpatialElement> {
        if (ocrBoxes.isEmpty()) return treeElements
        val merged = ArrayList<SpatialElement>(treeElements.size + ocrBoxes.size)
        merged.addAll(treeElements)
        var ocrSerial = 0
        for (box in ocrBoxes.sortedWith(compareBy({ it.topNorm / 15 }, { it.leftNorm }))) {
            val clean = box.text.trim().replace('\n', ' ').take(64)
            if (clean.isEmpty()) continue
            val cx = ((box.leftNorm + box.rightNorm) / 2).coerceIn(0, 1000)
            val cy = ((box.topNorm + box.bottomNorm) / 2).coerceIn(0, 1000)
            // OCR must not turn the contents of a protected field into prompt text or a tap target.
            if (treeElements.any { it.role == "pwd" && box.leftNorm < it.right && box.rightNorm > it.left &&
                    box.topNorm < it.bottom && box.bottomNorm > it.top }) continue
            val duplicated = merged.any { el ->
                el.text.isNotBlank() && abs(el.cx - cx) <= 45 && abs(el.cy - cy) <= 32 &&
                    (el.text.contains(clean, ignoreCase = true) || clean.contains(el.text, ignoreCase = true))
            }
            if (!duplicated && merged.size < 512) {
                val likelyAction = likelyClickableOcr(box, clean)
                merged.add(
                    SpatialElement(
                        id = "O${++ocrSerial}",
                        text = clean,
                        role = if (likelyAction) "btn" else "visual",
                        cx = cx,
                        cy = cy,
                        left = box.leftNorm.coerceIn(0, 1000),
                        top = box.topNorm.coerceIn(0, 1000),
                        right = box.rightNorm.coerceIn(0, 1000),
                        bottom = box.bottomNorm.coerceIn(0, 1000),
                        clickable = likelyAction,
                        editable = false,
                        scrollable = false,
                        checked = null,
                        focused = false,
                        source = Source.OCR_VISUAL,
                    ),
                )
            }
        }
        return merged
    }

    /** Runs fast on-device OCR on a live bitmap frame (or high-res local crop) to enrich sparse/WebView/game screens for text models. */
    suspend fun extractOcrBoxes(bitmap: Bitmap, roiHighResolution: Boolean = false): List<OcrBox> = try {
        SolVisionEngine.analyzeOcrBoxes(
            source = bitmap,
            maxSide = if (roiHighResolution) 1600 else 1080,
            highRecall = true,
            enableCjkExtraScripts = false,
            roiHighResolution = roiHighResolution,
        ).first
    } catch (ce: kotlinx.coroutines.CancellationException) {
        throw ce
    } catch (_: Throwable) {
        emptyList()
    }

    /** Builds the compact, zone-sorted spatial map text and deterministic layout hash. */
    fun buildSnapshot(
        packageName: String,
        screenWidth: Int,
        screenHeight: Int,
        elements: List<SpatialElement>,
        hasWebView: Boolean,
        keyboardVisible: Boolean,
        previousSignatures: Set<String> = emptySet(),
    ): Snapshot {
        val sorted = elements.sortedWith(compareBy({ it.cy / 24 }, { it.cx }))
        val interactiveCount = sorted.count { it.clickable || it.editable || it.checked != null }
        val bodyLabeled = sorted.count { it.cy in 150..850 && it.text.isNotBlank() }
        val sparse = interactiveCount <= 3 || hasWebView || bodyLabeled < 3
        var hash = 1469598103934665603L
        fun mix(s: String) {
            for (c in s) {
                hash = (hash xor c.code.toLong()) * 1099511628211L
            }
        }
        mix(packageName)
        mix("${screenWidth}x$screenHeight")
        mix(if (hasWebView) "web1" else "web0")
        mix(if (keyboardVisible) "kb1" else "kb0")
        // Hash every layout item, including elements that will be omitted from the compact prompt.
        sorted.forEach { mix(elementSignature(it)) }
        val promptElements = selectPromptElements(sorted, PROMPT_ELEMENT_LIMIT)

        val prompt = buildString {
            appendLine("SCREEN pkg=${packageName.ifBlank { "unknown" }} size=${screenWidth}x${screenHeight} coords=0..1000 kb=${if (keyboardVisible) "open" else "closed"} items=${sorted.size}")
            val overlay = sorted.firstOrNull { el ->
                !el.editable && (el.clickable || el.source == Source.OCR_VISUAL) && run {
                    val t = el.text.trim().lowercase()
                    t in OVERLAY_DISMISS_LABELS || (t.startsWith("跳过") && t.length <= 7) || (t.endsWith("跳过") && t.length <= 7)
                }
            }
            if (overlay != null) {
                appendLine("HINT dismissible_overlay=${overlay.promptId} \"${overlay.text}\" @(${overlay.centerX},${overlay.centerY})")
            }
            if (sorted.isEmpty()) {
                if (packageName.isBlank() || packageName.equals("unknown", ignoreCase = true)) {
                    appendLine("(standby virtual screen — no app is open yet; call open_app to launch the target app, or tell the user no app is currently open)")
                } else {
                    appendLine("(empty screen tree on $packageName — wait, scroll, back, home, or open_app)")
                }
            } else {
                var currentZone = ""
                for (el in promptElements) {
                    val zone = when {
                        el.cy < 150 -> "TOP_BAR"
                        el.cy > 860 -> "BOTTOM_BAR"
                        else -> "BODY"
                    }
                    if (zone != currentZone) {
                        currentZone = zone
                        appendLine("[$zone]")
                    }
                    val sig = elementSignature(el)
                    val isNew = previousSignatures.isNotEmpty() && sig !in previousSignatures
                    val flags = buildList {
                        add(el.role)
                        if (el.checked != null) add(if (el.checked) "on" else "off")
                        if (el.focused) add("focused")
                        if (isNew) add("NEW")
                    }.joinToString(",")
                    appendLine("${el.promptId} \"${el.text}\" @(${el.centerX},${el.centerY}) box=[${el.left},${el.top},${el.right},${el.bottom}] ($flags)")
                }
            }
        }
        return Snapshot(
            packageName = packageName,
            screenWidth = screenWidth,
            screenHeight = screenHeight,
            elements = sorted,
            hasWebView = hasWebView,
            keyboardVisible = keyboardVisible,
            interactiveCount = interactiveCount,
            sparse = sparse,
            layoutHash = hash,
            promptText = prompt,
        )
    }

    fun signaturesOf(snapshot: Snapshot): Set<String> = snapshot.elements.mapTo(HashSet(snapshot.elements.size)) {
        elementSignature(it)
    }

    /** Selects a compact model prompt while reserving capacity for top and bottom action bars. */
    internal fun selectPromptElements(elements: List<SpatialElement>, limit: Int = PROMPT_ELEMENT_LIMIT): List<SpatialElement> {
        if (elements.size <= limit) return elements.sortedWith(compareBy({ it.cy / 24 }, { it.cx }))
        val cap = limit.coerceAtLeast(1)
        val top = elements.filter { it.cy < 150 }.sortedWith(compareByDescending<SpatialElement> { promptRelevance(it) }.thenBy { it.cx })
        val bottom = elements.filter { it.cy > 860 }.sortedWith(compareByDescending<SpatialElement> { promptRelevance(it) }.thenBy { it.cx })
        val selected = LinkedHashMap<String, SpatialElement>()
        top.take(minOf(PROMPT_EDGE_QUOTA, cap / 3)).forEach { selected[it.id] = it }
        bottom.take(minOf(PROMPT_EDGE_QUOTA, cap / 3)).forEach { selected[it.id] = it }
        elements.asSequence()
            .filter { it.cy in 150..860 }
            .sortedWith(compareByDescending<SpatialElement> { promptRelevance(it) }.thenBy { it.cy }.thenBy { it.cx })
            .take((cap - selected.size).coerceAtLeast(0))
            .forEach { selected[it.id] = it }
        if (selected.size < cap) {
            elements.asSequence()
                .filterNot { it.id in selected }
                .sortedWith(compareByDescending<SpatialElement> { promptRelevance(it) }.thenBy { it.cy }.thenBy { it.cx })
                .take(cap - selected.size)
                .forEach { selected[it.id] = it }
        }
        return selected.values.sortedWith(compareBy({ it.cy / 24 }, { it.cx }))
    }

    internal fun likelyClickableOcr(box: OcrBox, text: String = box.text.trim()): Boolean {
        val clean = text.trim().lowercase()
        if (clean.isEmpty() || clean.length > 18) return false
        val actionWords = listOf(
            "确定", "取消", "提交", "发送", "继续", "下一步", "完成", "保存", "购买",
            "支付", "领取", "确认", "返回", "关闭", "跳过", "打开", "开始", "登录",
            "同意", "拒绝", "搜索", "刷新", "allow", "deny", "continue",
            "submit", "send", "save", "buy", "confirm", "cancel", "close", "next",
            "done", "start", "open", "skip", "search",
        )
        if (actionWords.any { clean == it || clean.startsWith("$it ") }) return true
        val width = (box.rightNorm - box.leftNorm).coerceAtLeast(0)
        val height = (box.bottomNorm - box.topNorm).coerceAtLeast(0)
        val inActionBar = box.topNorm >= 845 || box.bottomNorm <= 135
        return inActionBar && clean.length <= 8 && width in 20..360 && height in 10..100
    }

    private fun promptRelevance(el: SpatialElement): Int {
        var score = 0
        if (el.editable) score += 120
        if (el.clickable) score += 80
        if (el.checked != null) score += 55
        if (el.focused) score += 30
        if (el.text.length in 1..24) score += 12
        val lower = el.text.lowercase()
        if (listOf("确定", "提交", "继续", "购买", "支付", "保存", "确认", "下一步", "allow", "submit", "continue", "buy", "confirm").any(lower::contains)) score += 45
        if (el.role == "text" && !el.clickable) score -= 8
        return score
    }

    private val OVERLAY_DISMISS_LABELS = setOf(
        "跳过", "跳过广告", "关闭", "关闭广告", "暂不更新", "以后再说", "我知道了", "知道了",
        "skip", "skip ad", "close", "dismiss", "not now",
    )

    private fun elementSignature(el: SpatialElement): String =
        "${el.role}:${el.text}:${el.cx / 25}:${el.cy / 25}:${el.checked}"
}
