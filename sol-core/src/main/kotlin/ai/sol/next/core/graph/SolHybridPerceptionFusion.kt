/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.core.graph

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Pure-Algorithmic Tri-Modal Hybrid Perception Fusion Engine (`Native UI Tree ⊕ Visual SoM / OCR`).
 *
 * Works 100% standalone on-device (1600p dark-mode enhanced OCR + Rust SoM, ZERO GB10 dependency)
 * AND seamlessly fuses GB10 `OmniParser-v2.0` elements whenever online!
 */
object SolHybridPerceptionFusion {

    data class VisualBox(
        val id: Int,
        val kind: String,
        val role: String,
        val text: String,
        val xNorm: Int,
        val yNorm: Int,
        val conf: Double = 0.88,
    )

    data class VisualMatch(
        val id: Int,
        val label: String,
        val kind: String,
        val xNorm: Int,
        val yNorm: Int,
        val score: Int,
        val matchedQuery: String,
    )

    private val COORD_AT_REGEX = Regex("""@\(?\s*(\d{1,3})\s*,\s*(\d{1,3})\s*\)?""")
    private val QUOTED_LABEL_REGEX = Regex(""""([^"]*)"""")
    private val COMPACT_STRIP_REGEX = Regex("""[\s·•:：,，。!！?？\-_/|\\()（）\[\]【】"'`]+""")
    private val ASCII_TOKEN_SPLIT_REGEX = Regex("""[^a-z0-9]+""")

    data class TreeNodeInfo(
        val xNorm: Int,
        val yNorm: Int,
        val label: String,
        val compactLabel: String,
        val interactive: Boolean,
    )

    private val HYBRID_CANVAS_PACKAGES = listOf(
        "com.tencent.mm",
        "com.tencent.mobileqq",
        "com.ss.android.ugc.aweme",
        "com.ss.android.ugc.aweme.lite",
        "com.smile.gifmaker",
        "com.kuaishou.nebula",
        "com.dragon.read",
        "com.phoenix.read",
        "com.xingin.xhs",
        "com.taobao.taobao",
        "com.taobao.litetao",
        "com.taobao.idlefish",
        "com.fanli.android.fans",
        "com.jingdong.app.mall",
        "com.achievo.vipshop",
        "com.sankuai.meituan",
        "com.sankuai.meituan.takeoutnew",
        "com.dianping.v1",
        "com.wuba",
        "ctrip.android.view",
        "com.tongcheng.android",
        "com.MobileTicket",
        "com.eg.android.AlipayGphone",
        "com.chinamworld.main",
        "com.cmbchina.ccd.pluto.cmbActivity",
        "com.hexin.plat.android",
        "com.chinatelecom.bestpayclient",
        "com.ct.client",
        "com.tmri.app.main",
        "com.alibaba.android.rimet",
        "com.ss.android.lark",
        "com.tencent.wework",
        "com.xunmeng.pinduoduo",
        "tv.danmaku.bili",
        "com.qiyi.video",
        "com.tencent.qqlive",
        "com.hunantv.imgo",
        "air.tv.douyu.android",
        "com.duowan.kiwi",
        "com.ximalaya.ting.android",
        "com.ss.android.article.news",
        "com.baidu.searchbox",
        "com.quark.browser",
        "com.UCMobile",
        "com.xiaomi.smarthome",
        "com.mi.car.mobile",
        "com.zeekrlife.mobile",
    )

    private val CANVAS_FORCE_TOKENS = listOf(
        "jkchess", "tft", "jcc", "unity", "tmgp", "mihoyo", "sgame", "game", "flutter", "xweb",
    )

    private val CANVAS_VIEW_HINTS = listOf(
        "webview", "xweb", "surfaceview", "textureview", "flutterview", "appbrand", "miniprogram", "canvas",
    )

    private val ICON_SEMANTIC_HINTS: Map<String, List<String>> = mapOf(
        "search" to listOf("搜索", "查找", "放大镜", "search", "find", "magnifier"),
        "send" to listOf("发送", "发消息", "纸飞机", "send", "submit", "arrow"),
        "back" to listOf("返回", "后退", "上一页", "back", "navigate up", "left arrow"),
        "close" to listOf("关闭", "取消", "叉", "close", "dismiss", "cancel", "x", "×", "✕"),
        "add" to listOf("添加", "新建", "加号", "发布", "add", "plus", "new", "create", "+"),
        "more" to listOf("更多", "菜单", "三个点", "more", "menu", "overflow", "ellipsis", "…"),
        "settings" to listOf("设置", "齿轮", "settings", "gear", "config"),
        "share" to listOf("分享", "转发", "share", "forward"),
        "camera" to listOf("拍照", "相机", "扫一扫", "camera", "scan", "photo"),
        "voice" to listOf("语音", "按住说话", "麦克风", "voice", "mic", "microphone"),
        "emoji" to listOf("表情", "emoji", "sticker", "smiley"),
        "home" to listOf("首页", "主页", "home"),
        "like" to listOf("点赞", "赞", "喜欢", "红心", "like", "heart", "thumb"),
        "cart" to listOf("购物车", "cart", "basket"),
    )

    /**
     * Detects when native Accessibility / Shell tree is sparse or belongs to a hybrid/canvas app
     * so visual SoM / 1600p dark-mode OCR boxes should be fused underneath it.
     * Returns `false` for rich native UI screens & normal native lists so native navigation stays at ~5ms!
     */
    fun isSparseOrCanvasTree(treeSummary: String?, pkg: String = ""): Boolean {
        val clean = treeSummary?.trim().orEmpty()
        if (clean.isEmpty()) return true
        if (clean.contains("OmniParser-v2.0") || clean.contains("[#V1]") || clean.contains("[视觉融合补全")) {
            return false
        }
        val lowerPkg = pkg.trim().lowercase()
        if (lowerPkg.isNotEmpty() && CANVAS_FORCE_TOKENS.any { lowerPkg.contains(it) }) {
            return true
        }
        val nodes = extractTreeNodes(clean)
        val nodeLines = nodes.size
        // Speed-First Guard: keep normal native & super-app UI trees at ~5ms!
        // Trigger inline OCR fusion when Accessibility is genuinely sparse/blind (<= 3 nodes)
        // OR on half-native / half-WebView/Canvas hybrid screens (WeChat Mini-Programs, Meituan/Taobao H5, Flutter)
        // where top nav / bottom tab bars expose 4..24 native nodes while the main mid-viewport (`y in 180..860`)
        // is empty or filled only with unlabeled blank WebView/Canvas containers!
        if (nodeLines <= 3) return true

        var interactiveLines = 0
        var totalMidViewportNodes = 0
        var meaningfulMidViewportNodes = 0
        var blankMidViewportNodes = 0
        var totalLabelChars = 0

        for (node in nodes) {
            if (node.interactive) interactiveLines++
            val labelLen = node.compactLabel.length
            totalLabelChars += labelLen
            if (node.yNorm in 180..860) {
                totalMidViewportNodes++
                if (labelLen >= 1) {
                    meaningfulMidViewportNodes++
                } else {
                    blankMidViewportNodes++
                }
            }
        }

        // Rich normal native lists / content screens (even read-only order/article pages) have >= 3 labeled
        // mid-viewport nodes and substantial readable text -> never false-trigger OCR!
        val hasRichNativeContent = meaningfulMidViewportNodes >= 3 && totalLabelChars >= 16
        if (hasRichNativeContent && blankMidViewportNodes <= meaningfulMidViewportNodes) {
            return false
        }

        if (interactiveLines == 0 && nodeLines < 6 && !hasRichNativeContent) return true

        val isHybridSuperApp = lowerPkg.isNotEmpty() && HYBRID_CANVAS_PACKAGES.any { lowerPkg == it || lowerPkg.startsWith("$it.") }
        val lowerTree = clean.lowercase()
        val hasCanvasOrWebViewHint = CANVAS_VIEW_HINTS.any { it in lowerTree }

        // Hybrid Mini-Program / H5 / WebView / Flutter detector:
        // Top/bottom native chrome present, but main content area (`y in 180..860`) has < 2 meaningful labeled nodes!
        val maxChromeNodes = if (isHybridSuperApp || hasCanvasOrWebViewHint) 24 else 18
        if (nodeLines in 4..maxChromeNodes && meaningfulMidViewportNodes < 2) return true

        // Mid-viewport is dominated by unlabeled blank containers (e.g. WebView/MiniProgram exposing empty Views)
        if ((isHybridSuperApp || hasCanvasOrWebViewHint) &&
            totalMidViewportNodes >= 2 &&
            meaningfulMidViewportNodes < 3 &&
            blankMidViewportNodes * 2 >= totalMidViewportNodes
        ) {
            return true
        }
        return false
    }

    fun countTreeNodeLines(treeSummary: String): Int {
        if (treeSummary.isBlank()) return 0
        return treeSummary.lineSequence().count { raw ->
            val t = raw.trim()
            t.startsWith("[") && COORD_AT_REGEX.containsMatchIn(t)
        }
    }

    fun extractTreeNodeCenters(treeSummary: String): List<Pair<Int, Int>> =
        extractTreeNodes(treeSummary).map { it.xNorm to it.yNorm }

    fun extractTreeNodes(treeSummary: String): List<TreeNodeInfo> {
        if (treeSummary.isBlank()) return emptyList()
        val out = ArrayList<TreeNodeInfo>(32)
        for (line in treeSummary.lineSequence()) {
            val t = line.trim()
            if (!t.startsWith("[")) continue
            val m = COORD_AT_REGEX.find(t) ?: continue
            val x = m.groupValues[1].toIntOrNull() ?: continue
            val y = m.groupValues[2].toIntOrNull() ?: continue
            if (x !in 0..999 || y !in 0..999) continue
            val label = QUOTED_LABEL_REGEX.find(t)?.groupValues?.getOrNull(1)?.trim().orEmpty()
            val interactive = t.contains("]C\"") ||
                t.contains("]I\"") ||
                t.contains("]E\"") ||
                t.contains("[CLICK]") ||
                t.contains("[INPUT]") ||
                t.contains(" btn ") ||
                t.contains(" input ") ||
                t.contains(" tab ") ||
                t.contains(" switch ")
            out += TreeNodeInfo(
                xNorm = x,
                yNorm = y,
                label = label,
                compactLabel = compactNormalize(label),
                interactive = interactive,
            )
        }
        return out
    }

    /**
     * Merges non-overlapping visual boxes (`OmniParser-v2.0` or 1600p dark-mode enhanced OCR/SoM)
     * directly beneath an existing native UI tree with accurate spatial + text-normalized deduplication
     * (against both native A11y nodes AND already-selected visual boxes).
     */
    fun fuseTreeWithVisualBoxes(
        treeSummary: String,
        visualBoxes: List<VisualBox>,
        engineTag: String = "Local-1600p-SoM",
        latencyMs: Long = 0L,
        maxVisualExtras: Int = 24,
        dedupDx: Int = 34,
        dedupDy: Int = 28,
    ): String {
        val base = treeSummary.trim()
        if (visualBoxes.isEmpty()) return base
        val existingNodes = extractTreeNodes(base)
        val extras = ArrayList<VisualBox>(maxVisualExtras.coerceAtLeast(1))
        val extraCompactLabels = ArrayList<String>(maxVisualExtras.coerceAtLeast(1))

        for (el in visualBoxes) {
            if (extras.size >= maxVisualExtras.coerceAtLeast(1)) break
            val cx = el.xNorm.coerceIn(0, 999)
            val cy = el.yNorm.coerceIn(0, 999)
            val rawText = el.text.replace('\n', ' ').trim()
            val label = rawText.ifBlank { el.role.ifBlank { el.kind } }.replace('\n', ' ').trim()
            if (label.isEmpty()) continue
            val textCompact = compactNormalize(rawText)
            val labelCompact = compactNormalize(label)

            var dupWithA11y = false
            for (node in existingNodes) {
                val dx = abs(node.xNorm - cx)
                val dy = abs(node.yNorm - cy)
                val closeSpatial = dx <= dedupDx && dy <= dedupDy
                val sameRowWide = dy <= (dedupDy + 12) && dx <= (dedupDx * 2 + 16)
                val textMatchesNode = textCompact.isNotEmpty() && node.compactLabel.isNotEmpty() && (
                    node.compactLabel == textCompact ||
                        (textCompact.length >= 2 && node.compactLabel.contains(textCompact)) ||
                        (node.compactLabel.length >= 2 && textCompact.contains(node.compactLabel))
                    )
                if (closeSpatial) {
                    // Only keep a spatially overlapping visual box if the A11y node is blank/unlabeled
                    // OR the visual box carries genuinely distinct >=2-char text not present in that A11y node.
                    val enrichesBlankNode = node.compactLabel.isEmpty() && textCompact.length >= 2
                    val distinctFromNode = textCompact.length >= 2 && !textMatchesNode
                    if (!enrichesBlankNode && !distinctFromNode) {
                        dupWithA11y = true
                        break
                    }
                } else if (sameRowWide && textMatchesNode && textCompact.length >= 2) {
                    // Wide A11y container whose center is horizontally offset from its own left-aligned OCR text.
                    dupWithA11y = true
                    break
                }
            }
            if (dupWithA11y) continue

            // Deduplicate overlapping visual boxes (e.g. OCR line vs sub-element or double-pass OCR hits)
            var dupWithExtra = false
            for (i in extras.indices) {
                val prev = extras[i]
                val prevCompact = extraCompactLabels[i]
                val dx = abs(prev.xNorm.coerceIn(0, 999) - cx)
                val dy = abs(prev.yNorm.coerceIn(0, 999) - cy)
                val veryClose = dx <= (dedupDx / 2).coerceAtLeast(12) && dy <= (dedupDy / 2).coerceAtLeast(12)
                val sameTextNearby = dx <= dedupDx && dy <= dedupDy &&
                    labelCompact.isNotEmpty() && prevCompact.isNotEmpty() &&
                    (prevCompact == labelCompact || prevCompact.contains(labelCompact) || labelCompact.contains(prevCompact))
                if (veryClose || sameTextNearby) {
                    dupWithExtra = true
                    break
                }
            }
            if (dupWithExtra) continue

            extras += el
            extraCompactLabels += labelCompact
        }
        if (extras.isEmpty()) return base

        return buildString(base.length + extras.size * 42 + 96) {
            if (base.isNotEmpty()) appendLine(base)
            append("[视觉融合补全 ").append(engineTag)
            if (latencyMs > 0L) append("·").append(latencyMs).append("ms")
            append("·+").append(extras.size).appendLine("目标，支持直接 c #V编号]")
            for (el in extras) {
                val label = el.text.ifBlank { el.role.ifBlank { el.kind } }.replace('\n', ' ').trim().take(32)
                append("[#V").append(el.id).append("][").append(el.kind.ifBlank { "ui" }).append("]\"")
                    .append(label).append("\"@").append(el.xNorm.coerceIn(0, 999)).append(',').append(el.yNorm.coerceIn(0, 999))
                    .append('\n')
            }
        }.trimEnd()
    }

    /** Sub-millisecond local multi-candidate bilingual + icon-semantic visual matcher. */
    fun matchBestVisualBox(
        elements: List<VisualBox>,
        candidates: List<String>,
        fuzzyScorer: (String, String) -> Float = ::defaultBigramDice,
    ): VisualMatch? {
        if (elements.isEmpty() || candidates.isEmpty()) return null
        val cleanCandidates = candidates.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (cleanCandidates.isEmpty()) return null

        var best: VisualMatch? = null
        var bestConf = -1.0
        var bestLen = Int.MAX_VALUE
        for (q in cleanCandidates) {
            val qLower = q.lowercase()
            val qCompact = compactNormalize(q)
            val qIconClasses = matchingIconClasses(qLower)

            for (el in elements) {
                val rawText = el.text.trim()
                val rawRole = el.role.trim()
                val primaryLabel = rawText.ifBlank { rawRole.ifBlank { el.kind } }
                if (primaryLabel.isEmpty()) continue

                val score = scoreCandidateAgainstBox(
                    q = q,
                    qLower = qLower,
                    qCompact = qCompact,
                    qIconClasses = qIconClasses,
                    elText = rawText,
                    elRole = rawRole,
                    elKind = el.kind,
                    elConf = el.conf,
                    fuzzyScorer = fuzzyScorer,
                )
                val curBest = best
                val threshold = curBest?.score ?: 64
                val isStrictlyBetter = score > threshold
                val isBetterTie = curBest != null && score == threshold && (
                    el.conf > bestConf + 0.02 ||
                        (abs(el.conf - bestConf) <= 0.02 && primaryLabel.length < bestLen)
                    )
                if (isStrictlyBetter || isBetterTie) {
                    best = VisualMatch(
                        id = el.id,
                        label = primaryLabel.take(36),
                        kind = el.kind.ifBlank { "ui" },
                        xNorm = el.xNorm.coerceIn(0, 999),
                        yNorm = el.yNorm.coerceIn(0, 999),
                        score = score,
                        matchedQuery = q,
                    )
                    bestConf = el.conf
                    bestLen = primaryLabel.length
                }
            }
        }
        return best
    }

    fun matchBestSomElement(
        elements: Collection<SomElement>,
        candidates: List<String>,
        fuzzyScorer: (String, String) -> Float = ::defaultBigramDice,
    ): VisualMatch? {
        if (elements.isEmpty() || candidates.isEmpty()) return null
        val boxes = elements.map { s ->
            VisualBox(id = s.id, kind = "som", role = "", text = s.label, xNorm = s.xNorm, yNorm = s.yNorm, conf = 0.85)
        }
        return matchBestVisualBox(boxes, candidates, fuzzyScorer)
    }

    private fun scoreCandidateAgainstBox(
        q: String,
        qLower: String,
        qCompact: String,
        qIconClasses: Set<String>,
        elText: String,
        elRole: String,
        elKind: String,
        elConf: Double,
        fuzzyScorer: (String, String) -> Float,
    ): Int {
        val textLower = elText.lowercase()
        val roleLower = elRole.lowercase()
        val textCompact = compactNormalize(elText)
        val roleCompact = compactNormalize(elRole)
        val singleAsciiQuery = qLower.length == 1 && qLower[0].code < 128

        var base = 0
        when {
            textLower.isNotEmpty() && textLower == qLower -> base = 130
            qCompact.length >= 2 && textCompact.isNotEmpty() && textCompact == qCompact -> base = 122
            roleLower.isNotEmpty() && roleLower == qLower -> base = 114
            !singleAsciiQuery && textLower.isNotEmpty() && textLower.startsWith(qLower) -> {
                val tightness = (qLower.length.toFloat() / textLower.length.coerceAtLeast(1)).coerceIn(0.25f, 1f)
                base = (96 + (tightness * 18f)).roundToInt()
            }
            !singleAsciiQuery && textLower.isNotEmpty() && textLower.contains(qLower) -> {
                val tightness = (qLower.length.toFloat() / textLower.length.coerceAtLeast(1)).coerceIn(0.15f, 1f)
                base = (78 + (tightness * 22f)).roundToInt()
            }
            qCompact.length >= 2 && textCompact.isNotEmpty() && textCompact.contains(qCompact) -> {
                val tightness = (qCompact.length.toFloat() / textCompact.length.coerceAtLeast(1)).coerceIn(0.15f, 1f)
                base = (75 + (tightness * 20f)).roundToInt()
            }
            textLower.length >= 2 && qLower.contains(textLower) && textLower.length * 2 >= qLower.length -> {
                base = 82
            }
            !singleAsciiQuery && roleLower.isNotEmpty() && roleLower.contains(qLower) -> base = 76
            qCompact.length >= 2 && roleCompact.isNotEmpty() && roleCompact.contains(qCompact) -> base = 72
            else -> {
                val bestText = if (elText.isNotEmpty()) elText else elRole
                if (bestText.isNotEmpty() && q.length >= 2) {
                    val sim = fuzzyScorer(qLower, bestText.lowercase())
                    if (sim >= 0.72f) base = (sim * 88f).roundToInt()
                }
            }
        }

        if (base < 75 && qIconClasses.isNotEmpty()) {
            val textTokens = ASCII_TOKEN_SPLIT_REGEX.split(textLower).filterTo(HashSet()) { it.isNotEmpty() }
            val roleTokens = ASCII_TOKEN_SPLIT_REGEX.split(roleLower).filterTo(HashSet()) { it.isNotEmpty() }
            val iconHit = qIconClasses.any { cls ->
                ICON_SEMANTIC_HINTS[cls].orEmpty().any { alias ->
                    matchesIconAlias(alias, textLower, roleLower, textTokens, roleTokens)
                }
            }
            if (iconHit) {
                base = maxOf(base, if (elKind.equals("icon", ignoreCase = true)) 92 else 84)
            }
        }

        if (base <= 0) return 0
        val confBonus = ((elConf.coerceIn(0.0, 1.0) - 0.5) * 10.0).roundToInt().coerceIn(-4, 6)
        val conciseBonus = if (elText.length in 1..14) 4 else 0
        return base + confBonus + conciseBonus
    }

    /**
     * Prevents single-character aliases (like `"x"` in `"close"` matching `"text"` in `role="text"`!)
     * from triggering catastrophic false-positive icon matches on arbitrary OCR boxes.
     */
    private fun matchesIconAlias(
        alias: String,
        textLower: String,
        roleLower: String,
        textTokens: Set<String>,
        roleTokens: Set<String>,
    ): Boolean {
        if (alias.isEmpty()) return false
        val isAscii = alias.all { it.code < 128 }
        if (alias.length == 1) {
            return textLower == alias || roleLower == alias ||
                (isAscii && (alias in textTokens || alias in roleTokens))
        }
        if (isAscii) {
            if (' ' in alias) {
                return textLower.contains(alias) || roleLower.contains(alias)
            }
            return alias in textTokens || alias in roleTokens
        }
        return textLower.contains(alias) || roleLower.contains(alias)
    }

    private fun matchingIconClasses(qLower: String): Set<String> {
        val qTokens = ASCII_TOKEN_SPLIT_REGEX.split(qLower).filterTo(HashSet()) { it.isNotEmpty() }
        val matched = LinkedHashSet<String>()
        for ((cls, aliases) in ICON_SEMANTIC_HINTS) {
            if (aliases.any { alias ->
                    if (alias.length == 1) {
                        qLower == alias || (alias[0].code < 128 && alias in qTokens)
                    } else if (alias.all { it.code < 128 } && ' ' !in alias) {
                        alias in qTokens
                    } else {
                        qLower == alias || qLower.contains(alias)
                    }
                }
            ) {
                matched += cls
            }
        }
        return matched
    }

    internal fun compactNormalize(raw: String): String =
        raw.trim().lowercase().replace(COMPACT_STRIP_REGEX, "")

    internal fun defaultBigramDice(a: String, b: String): Float {
        val sa = compactNormalize(a)
        val sb = compactNormalize(b)
        if (sa.isEmpty() || sb.isEmpty()) return 0f
        if (sa == sb) return 1f
        if (sa.length < 2 || sb.length < 2) {
            return if (sa.contains(sb) || sb.contains(sa)) 0.75f else 0f
        }
        val mapA = HashMap<String, Int>(sa.length)
        for (i in 0 until sa.length - 1) {
            val bg = sa.substring(i, i + 2)
            mapA[bg] = (mapA[bg] ?: 0) + 1
        }
        var overlap = 0
        for (i in 0 until sb.length - 1) {
            val bg = sb.substring(i, i + 2)
            val count = mapA[bg] ?: 0
            if (count > 0) {
                overlap++
                mapA[bg] = count - 1
            }
        }
        return (2f * overlap) / ((sa.length - 1) + (sb.length - 1)).toFloat()
    }
}
