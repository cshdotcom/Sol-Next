// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.kernel.SolNativeKernel.PrunedUiNode

/** Preserve the Shell service's visible row order for an explicit full-page lookup.
 * The ordinary 48-item prompt pruner still serves all other callers. */
internal object CliShellIndex {
    fun read(body: String): List<PrunedUiNode> = buildList {
        for (line in body.lineSequence().take(720)) {
            val row = line.split('\t')
            if (row.size < 16 || row[11] != "1" || row[12] != "0") continue
            val x = row[13].toIntOrNull()?.takeIf { it in 0..999 } ?: continue
            val y = row[14].toIntOrNull()?.takeIf { it in 0..999 } ?: continue
            if ((row[15].toIntOrNull() ?: 0) <= 0) continue
            val tag = when {
                row[6] == "1" -> "I"
                row[7] == "1" -> if (row[8] == "1") "S1" else "S0"
                row[5] == "1" -> "C"
                row[9] == "1" -> "R"
                else -> "T"
            }
            val label = if (tag == "I") "" else row[1].ifBlank { row[2] }.ifBlank { row[3] }.trim().take(512)
            add(PrunedUiNode(size + 1, tag, label, row[4].substringAfterLast('/').trim(), x, y, row[10] == "1"))
        }
    }
}
