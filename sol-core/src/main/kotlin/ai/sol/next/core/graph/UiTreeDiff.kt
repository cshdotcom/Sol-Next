/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
 */

package ai.sol.next.core.graph

/**
 * Incremental UI-Tree Diff Compressor (Sol Next v6.5.0).
 *
 * When consecutive actions stay within the same app package and >= 50% of pruned widget lines
 * remain unchanged, emits a compact delta (`[+] 新增` / `[-] 移除`) instead of resending 1,600
 * chars of duplicate navigation bars & list headers—cutting per-step input tokens by 55–75%.
 */
object UiTreeDiff {

    data class ModalHint(
        val kind: String,
        val dismissLabel: String,
    )

    private val MODAL_RULES: List<Pair<String, Regex>> = listOf(
        "开屏或插屏广告" to Regex("(跳过广告|关闭广告)"),
        "版本更新弹窗" to Regex("(暂不更新|以后再说|稍后再说|忽略此版本|暂不升级)"),
        "评分诱导弹窗" to Regex("(残忍拒绝|下次再说|以后再评)"),
        "权限或协议弹窗" to Regex("(仅在使用中允许|仅使用期间允许|使用时允许|同意并继续)"),
        "广告倒计时跳过" to Regex("跳过"),
    )

    fun detectBlockingModal(screenTree: String): ModalHint? {
        if (screenTree.isBlank()) return null
        val lines = screenTree.lineSequence().map(String::trim).filter(String::isNotEmpty).toList()
        val fullLower = screenTree.lowercase()
        for ((kind, regex) in MODAL_RULES) {
            for (line in lines) {
                val m = regex.find(line) ?: continue
                if (kind == "广告倒计时跳过") {
                    val hasAdContext = line.contains("广告") || line.contains("秒") ||
                        Regex("\\d+\\s*[sS秒]").containsMatchIn(line) ||
                        fullLower.contains("广告") || line == "跳过" || line.endsWith("跳过")
                    if (!hasAdContext) continue
                }
                return ModalHint(kind = kind, dismissLabel = m.value)
            }
        }
        return null
    }

    fun compactWithRecoveryHints(
        previous: String,
        current: String,
        consecutiveNoChangeCount: Int,
        maxChars: Int = 1_600,
    ): String {
        val safeMax = maxChars.coerceAtLeast(64)
        val base = compactIfSameScreen(previous, current, safeMax)
        val hints = buildList {
            detectBlockingModal(current)?.let { m ->
                add("[⚡弹窗直通: 检测到${m.kind}，优先点击「${m.dismissLabel}」跳过]")
            }
            if (consecutiveNoChangeCount >= 2) {
                add("[⚡停滞自愈: 画面连续${consecutiveNoChangeCount}步像素零变化，已强制视觉重定位并屏蔽失效坐标；严禁重复同一盲点坐标，请改用下方最新 [#V编号] 目标、os_click_and_type、os_crop_refine、滚动或返回换路]")
            }
        }
        if (hints.isEmpty()) return base.take(safeMax)
        val header = hints.joinToString("\n")
        if (header.length >= safeMax) return header.take(safeMax)
        val remain = safeMax - header.length - 1
        return if (remain > 0 && base.isNotBlank()) "$header\n${base.take(remain)}" else header.take(safeMax)
    }

    private fun extractPackageHeader(tree: String): String {
        val firstLines = tree.lineSequence().take(4).joinToString(" ")
        val pkgMatch = Regex("pkg=([a-zA-Z0-9_.-]+)").find(firstLines)
            ?: Regex("\\[当前应用]\\s*([a-zA-Z0-9_.-]+)").find(firstLines)
        return pkgMatch?.groupValues?.getOrNull(1).orEmpty()
    }

    /**
     * Computes a compact incremental diff if [previous] and [current] belong to the same app and
     * the delta is meaningfully shorter than [current]; otherwise returns [current] unchanged.
     */
    fun compactIfSameScreen(previous: String, current: String, maxChars: Int = 1_600): String {
        val curTrim = current.trim()
        if (curTrim.length < 180 || previous.isBlank()) return curTrim.take(maxChars)

        val prevPkg = extractPackageHeader(previous)
        val curPkg = extractPackageHeader(curTrim)
        if (prevPkg.isNotBlank() && curPkg.isNotBlank() && prevPkg != curPkg) {
            return curTrim.take(maxChars)
        }

        val prevLines = previous.lineSequence().map(String::trim).filter(String::isNotEmpty).toList()
        val curLines = curTrim.lineSequence().map(String::trim).filter(String::isNotEmpty).toList()
        if (prevLines.size < 6 || curLines.size < 6) return curTrim.take(maxChars)

        val prevSet = prevLines.toHashSet()
        val curSet = curLines.toHashSet()
        val unchanged = curLines.count { it in prevSet }
        val overlapRatio = unchanged.toFloat() / curLines.size.toFloat()
        if (overlapRatio < 0.55f) return curTrim.take(maxChars)

        val added = curLines.filter { it !in prevSet }
        val removed = prevLines.filter { it !in curSet }

        if (added.isEmpty() && removed.isEmpty()) {
            val header = curLines.firstOrNull().orEmpty()
            return "[屏幕增量变化 · 无实质变更（$unchanged 项未变）]\n$header"
        }

        val diffText = buildString {
            appendLine("[屏幕增量变化 · 同页 $unchanged 项未变]")
            curLines.firstOrNull()?.let { appendLine(it) }
            if (added.isNotEmpty()) {
                appendLine("[+] 新增/变化(${added.size}):")
                added.take(20).forEach { appendLine("+ $it") }
            }
            if (removed.isNotEmpty()) {
                appendLine("[-] 消失(${removed.size}): ${removed.take(6).joinToString(" | ").take(240)}")
            }
        }.trim()

        return if (diffText.length + 40 < curTrim.length) diffText.take(maxChars) else curTrim.take(maxChars)
    }
}
