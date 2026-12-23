// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.core.rsi.RsiSkillCompiler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class ShellHierarchyHashTest {
    private val prefix = "mode=background_virtual_display\n"
    private val header = "d=7 pkg=test.calendar 1080x2400 (无障碍直通·Rust剪枝 100->48 -52% 151us)"
    private val node = """[1]btn"日程"@200,300"""
    private fun hash(text: String) = shellHierarchyHash("test.calendar", "Calendar", text)

    @Test fun shellAndCachedTreesIgnoreOnlyDiagnosticTimingAndWrapping() {
        val tree = header + "\n" + node
        val cached = prefix + tree.replace("151us", "152us").replace("\n", "\r\n")
        assertEquals(hash(tree), hash(cached))
        val legacy = tree.replace("无障碍直通·", "")
        assertEquals(hash(legacy), hash(prefix + legacy.replace("151us", "7us")))
        assertNotEquals(hash(tree), hash(tree.replace("1080x2400", "2400x1080")))
        assertNotEquals(hash(tree), hash(tree.replace("test.calendar", "test.maps")))
        assertNotEquals(hash(tree), shellHierarchyHash("test.calendar", "OtherActivity", tree))
    }

    @Test fun lastControlStillParticipatesInBothPaths() {
        val body = (1..48).joinToString("\n") { node.replace("[1]", "[$it]") }
        val tree = header + "\n" + body
        assertNotEquals(hash(tree), hash(tree.replace("[48]btn", "[48]edit")))
        assertNotEquals(hash(prefix + tree), hash(prefix + tree.replace("[48]btn", "[48]edit")))
        assertNotEquals(hash(tree), hash(tree.substringBeforeLast('@') + "*@200,300"))
    }

    @Test fun unknownAndUnstructuredSummariesKeepTheirOriginalHash() {
        for (summary in listOf("", node, prefix + node, prefix + prefix + node,
            "status 151us\n$node", "d=7 pkg=test.calendar 1080x2400\n$node",
            "Title\n$header\n$node", header + " dialog\n" + node)) {
            val expected = RsiSkillCompiler.computeViewHierarchyHash("test.calendar", "Calendar", summary.lines().take(48))
            assertEquals(expected, hash(summary))
        }
        assertNotEquals(hash("status 151us"), hash("status 152us"))
    }

    @Test fun ocrTimingsAreNotPageChangesButContentIs() {
        val text = "mode=background_virtual_display display=7 foreground=test.calendar screen=1080x2400 ocrMs=3\n日程"
        assertEquals(hash(text), hash(text.replace("ocrMs=3", "ocrMs=26")))
        assertNotEquals(hash(text), hash(text.replace("日程", "联系人")))
    }
}
