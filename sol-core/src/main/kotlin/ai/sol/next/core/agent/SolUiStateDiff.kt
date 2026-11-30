/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
 */

package ai.sol.next.core.agent

/**
 * Structured, deterministic before → after screen state diff computed after every OS action.
 * Tells the agent immediately whether an action genuinely changed the UI, switched pages,
 * toggled a switch, filled an input, scrolled content, or produced ZERO delta (silent no-op!).
 */
data class UiStateDiff(
    val pkgChanged: Boolean,
    val activityChanged: Boolean,
    val changed: Boolean,
    val addedLabels: List<String> = emptyList(),
    val removedLabels: List<String> = emptyList(),
    val stateChanges: List<String> = emptyList(),
    val scrollState: String = "",
    val summaryLine: String,
)

object SolUiStateDiff {
    private val DIALOG_CUE_REGEX = Regex(
        """(确定|取消|允许|拒绝|跳过|关闭|我知道了|知道了|同意|弹窗|提示|登录|验证|confirm|cancel|allow|deny|dismiss)""",
        RegexOption.IGNORE_CASE,
    )

    fun compute(
        before: UiSnapshot?,
        after: UiSnapshot,
        scrollHint: String = "",
    ): UiStateDiff {
        if (before == null) {
            return UiStateDiff(
                pkgChanged = true,
                activityChanged = true,
                changed = true,
                summaryLine = "INITIAL pkg=${after.pkg.ifBlank { "unknown" }} elems=${after.elements.size}",
            )
        }

        val pkgChanged = before.pkg.isNotBlank() && after.pkg.isNotBlank() &&
            !before.pkg.equals(after.pkg, ignoreCase = true)
        val actChanged = before.activity.isNotBlank() && after.activity.isNotBlank() &&
            !before.activity.equals(after.activity, ignoreCase = true)

        val beforeLabels = before.elements.mapNotNull { it.displayName.takeIf(String::isNotBlank) }.toSet()
        val afterLabels = after.elements.mapNotNull { it.displayName.takeIf(String::isNotBlank) }.toSet()
        val added = (afterLabels - beforeLabels).take(8).toList()
        val removed = (beforeLabels - afterLabels).take(6).toList()

        // Track meaningful state transitions on matching elements (switches, tabs, disabled, editable values),
        // falling back to unique (role + resourceId/label) matching when dynamic expansion shifts vertical bounds!
        val stateChanges = mutableListOf<String>()
        val beforeByKey = before.elements.associateBy { it.fingerprintKey() }
        val beforeUniqueIdentity = before.elements
            .groupBy { "${it.role}:${it.resourceId.ifBlank { it.label.take(28) }}" }
            .filterValues { it.size == 1 }
            .mapValues { it.value.first() }
        val afterIdentityCounts = after.elements.groupingBy { "${it.role}:${it.resourceId.ifBlank { it.label.take(28) }}" }.eachCount()

        for (el in after.elements) {
            val idKey = "${el.role}:${el.resourceId.ifBlank { el.label.take(28) }}"
            val prev = beforeByKey[el.fingerprintKey()]
                ?: if (afterIdentityCounts[idKey] == 1 && !idKey.endsWith(":")) beforeUniqueIdentity[idKey] else null
            if (prev == null) continue
            val prevSig = prev.stateSignature()
            val curSig = el.stateSignature()
            if (prevSig != curSig && (prevSig.isNotBlank() || curSig.isNotBlank())) {
                val name = el.displayName.ifBlank { "#${el.id}" }.take(20)
                stateChanges += "$name: ${prevSig.ifBlank { "NORMAL" }}->${curSig.ifBlank { "NORMAL" }}"
                if (stateChanges.size >= 5) break
            }
        }
        val prevFocusText = before.focusedInput?.text.orEmpty()
        val curFocusText = after.focusedInput?.text.orEmpty()
        if (prevFocusText != curFocusText) {
            stateChanges += "focused_input: \"${prevFocusText.take(24)}\"->\"${curFocusText.take(24)}\""
        } else if ((before.focusedInput == null) != (after.focusedInput == null)) {
            stateChanges += if (after.focusedInput != null) "input_focused" else "input_unfocused"
        }

        val hashChanged = before.structuralHash.isNotBlank() &&
            after.structuralHash.isNotBlank() &&
            before.structuralHash != after.structuralHash
        val pixelChanged = before.frameDHash.isNotBlank() &&
            after.frameDHash.isNotBlank() &&
            before.frameDHash != after.frameDHash
        // Zero-Accessibility OpenGL/Unity/Cocos game canvas: never falsely declare NO_CHANGE
        // when A11y tree is empty and no pixel dHash baseline is available (e.g. Display 0 card taps).
        val canvasBlindTap = before.isGameOrCanvas && after.isGameOrCanvas &&
            before.nativeElementCount == 0 && after.nativeElementCount == 0 &&
            (before.frameDHash.isBlank() || after.frameDHash.isBlank())
        val boundsShifted = !pkgChanged && !actChanged && added.isEmpty() && removed.isEmpty() &&
            hasSubstantialBoundsShift(before.elements, after.elements)
        val countShiftedWithoutHash = before.structuralHash.isBlank() && after.structuralHash.isBlank() &&
            kotlin.math.abs(after.elements.size - before.elements.size) >= 2

        val changed = pkgChanged || actChanged || hashChanged || pixelChanged || canvasBlindTap ||
            added.isNotEmpty() || removed.isNotEmpty() ||
            stateChanges.isNotEmpty() || boundsShifted || countShiftedWithoutHash

        val likelyNewDialog = !pkgChanged && added.isNotEmpty() &&
            added.size <= 10 &&
            (removed.size <= 2 || after.elements.size > before.elements.size) &&
            added.any { DIALOG_CUE_REGEX.containsMatchIn(it) }

        val effectiveScroll = when {
            scrollHint.isNotBlank() -> scrollHint
            !changed -> "NO_CHANGE"
            boundsShifted || added.isNotEmpty() || removed.isNotEmpty() -> "MOVED"
            else -> ""
        }

        val summary = buildString {
            if (!changed) {
                when {
                    scrollHint == "AT_EDGE" ->
                        append("NO_CHANGE (列表已到达边缘，请停止同方向翻页，改用搜索、返回或汇总结果)")
                    after.focusedInput != null || after.elements.any { it.editable } ->
                        append("NO_CHANGE (界面无变化；若输入框已就绪可直接 ui_type，否则请核对目标元素或换搜索/滚动)")
                    else ->
                        append("NO_CHANGE (界面无变化，刚才动作可能无效、被遮挡或已到边缘；请核对 #id/坐标或换路径)")
                }
            } else {
                append("CHANGED")
                if (pkgChanged) append(" pkg:${before.pkg}->${after.pkg}")
                if (actChanged) append(" act:${after.activity.substringAfterLast('.')}")
                if (likelyNewDialog) append(" [弹窗/浮层]")
                if (stateChanges.isNotEmpty()) {
                    append(" state=[").append(stateChanges.joinToString("; ")).append(']')
                }
                if (added.isNotEmpty()) {
                    append(" +[").append(added.take(5).joinToString(",") { it.take(16) }).append(']')
                }
                if (removed.isNotEmpty() && added.size < 4) {
                    append(" -[").append(removed.take(3).joinToString(",") { it.take(16) }).append(']')
                }
                if (boundsShifted && added.isEmpty() && stateChanges.isEmpty()) {
                    append(" (列表位置已滚动)")
                } else if (pixelChanged && !pkgChanged && !actChanged && added.isEmpty() && stateChanges.isEmpty()) {
                    append(" (画面像素已更新)")
                } else if (canvasBlindTap && !pkgChanged && !actChanged && added.isEmpty() && stateChanges.isEmpty()) {
                    append(" (游戏/画布动作已下发，请看最新高清图)")
                } else if (countShiftedWithoutHash && !pkgChanged && !actChanged && added.isEmpty() && stateChanges.isEmpty()) {
                    append(" (控件数量变化:${before.elements.size}->${after.elements.size})")
                }
            }
        }

        return UiStateDiff(
            pkgChanged = pkgChanged,
            activityChanged = actChanged,
            changed = changed,
            addedLabels = added,
            removedLabels = removed,
            stateChanges = stateChanges,
            scrollState = effectiveScroll,
            summaryLine = summary,
        )
    }

    /**
     * Detects genuine viewport scrolling without false positives from duplicate labels
     * (e.g. multiple "加入购物车" or "开启" controls on the same page): compares ONLY labels
     * that occur uniquely once in both [before] and [after].
     */
    private fun hasSubstantialBoundsShift(before: List<UiElement>, after: List<UiElement>): Boolean {
        if (before.isEmpty() || after.isEmpty()) return false
        val beforeUnique = before
            .filter { it.label.isNotBlank() }
            .groupBy { it.label }
            .filterValues { it.size == 1 }
            .mapValues { it.value.first() }
        if (beforeUnique.isEmpty()) return false
        val afterCounts = after.filter { it.label.isNotBlank() }.groupingBy { it.label }.eachCount()

        var shifted = 0
        var comparable = 0
        var largeSingleShift = false
        for (el in after) {
            if (el.label.isBlank() || afterCounts[el.label] != 1) continue
            val prev = beforeUnique[el.label] ?: continue
            comparable++
            val dy = kotlin.math.abs(el.bounds.centerY - prev.bounds.centerY)
            val dx = kotlin.math.abs(el.bounds.centerX - prev.bounds.centerX)
            if (dy >= 35 || dx >= 35) {
                shifted++
                if (dy >= 80 || dx >= 80) largeSingleShift = true
                if (shifted >= 2) return true
            }
        }
        return comparable in 1..2 && largeSingleShift
    }
}
