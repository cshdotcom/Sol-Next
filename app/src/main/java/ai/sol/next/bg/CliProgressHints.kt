// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

/** Four recent fingerprints of visible UI. Hints never decide an action,
 * suppress a legitimate repeat, or qualify as evidence of completion. */
internal class CliProgressHints {
    private val recent = LongArray(4)
    private var n = 0
    private var repeats = 0

    fun clear() {
        recent.fill(0)
        n = 0
        repeats = 0
    }

    fun record(value: Long): String {
        val same = n >= 1 && recent[(n-1) and 3] == value
        val cycle = n >= 3 && !same && recent[(n-2) and 3] == value &&
            recent[(n-3) and 3] == recent[(n-1) and 3]
        repeats = if (same) (repeats + 1).coerceAtMost(99) else 0
        recent[n and 3] = value
        n++
        return when {
            cycle -> "\nview_hint=cycle 两个视图反复切换。核对目标、入口和已完成项，换路径或说明受阻，勿重放操作。"
            repeats >= 2 -> "\nview_hint=unchanged repeats=$repeats 可见控件没有变化。核对结果，改用 find、条件等待或其他可见入口。勿重复提交。"
            same -> "\nview_hint=unchanged 可见控件未变，核对状态后再决定下一步。"
            else -> ""
        }
    }
}
