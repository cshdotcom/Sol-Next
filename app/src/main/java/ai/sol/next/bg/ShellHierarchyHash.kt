// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.core.rsi.RsiSkillCompiler

// Only recognize headers produced by the two tree readers. User text can contain "us" too.
private val prunedTreeHeader = Regex(
    """(d=-?\d+ pkg=\S+ \d+x\d+) \((?:无障碍直通·)?Rust剪枝 \d+->\d+ -\d+% \d+us\)"""
)
private val timedOcrHeader = Regex(
    """(mode=background_virtual_display display=\d+ foreground=\S* screen=\d+x\d+) ocrMs=\d+"""
)

internal fun shellHierarchyHash(pkg: String, activity: String, summary: String): String {
    val lines = summary.lineSequence().iterator()
    val first = lines.next()
    val wrapped = first == "mode=background_virtual_display" || first == "mode=harmony_offscreen_virtual_display"
    val hasPrefix = wrapped && lines.hasNext()
    val header = if (hasPrefix) lines.next() else first
    val stable = prunedTreeHeader.matchEntire(header)?.groupValues?.get(1)
        ?: timedOcrHeader.matchEntire(header)?.groupValues?.get(1)
    val structure = ArrayList<String>(48)
    if (stable != null) {
        // Keep display/package/geometry and all 48 nodes within the compiler's 48-line budget.
        structure.add(if (lines.hasNext()) stable + " " + lines.next() else stable)
    } else {
        structure.add(first)
        if (hasPrefix) structure.add(header)
    }
    while (structure.size < 48 && lines.hasNext()) structure.add(lines.next())
    return RsiSkillCompiler.computeViewHierarchyHash(pkg, activity, structure)
}
