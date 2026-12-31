// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SolShellUiTreeFlagsTest {
    private fun row(enabled: Boolean, window: Int = -1, trailer: String = ""): String = buildString {
        // A label and resource name are user-controlled data and may look like a trailer.
        append("android.widget.Button\td=1\t\t\td=1\t")
        SolShellUiTree.appendTsvFlags(this, enabled, clickable = true, editable = true, checkable = true,
            checked = true, scrollable = true, selected = true)
        append("1\t0\t250\t375\t120704")
        append(trailer)
        SolShellUiTree.finishTsvRow(this, enabled, window)
    }

    @Test fun enabledRowsRemainByteCompatibleAndLabelsCannotDisableControls() {
        val raw = row(true)
        assertEquals("android.widget.Button\td=1\t\t\td=1\t1\t1\t1\t1\t1\t1\t1\t0\t250\t375\t120704\n", raw)
        val fields = raw.trimEnd().split('\t')
        assertEquals(16, fields.size)
        assertFalse(SolShellUiTree.disabledTsvRow(fields))
        assertFalse(SolShellUiTree.disabledTsvRow(fields + "w=0"))
        val marker = CliTreeElements.marker(10, 2, 400, 1600)
        val grouped = row(true, trailer = "\tp=$marker\tb=16,416,344,784,0").trimEnd().split('\t')
        assertEquals(marker, CliTreeElements.shellMarker(grouped))
        assertFalse(SolShellUiTree.disabledTsvRow(grouped))
    }

    @Test fun disabledRowsPreserveCheckedSelectedGeometryAndWindowButExposeNoAction() {
        val raw = row(false, window = 12, trailer = "\tb=16,416,344,784,0")
        val fields = raw.trimEnd().split('\t')
        assertEquals(19, fields.size)
        assertEquals(listOf("0", "0", "0", "1", "0", "1"), fields.subList(5, 11))
        assertEquals(listOf("b=16,416,344,784,0", "d=1", "w=12"), fields.drop(16))
        assertTrue(SolShellUiTree.disabledTsvRow(fields))
        assertTrue(SolShellUiTree.disabledTsvRow(fields.dropLast(1)))
        assertTrue(SolShellUiTree.disabledTsvRow(row(false).trimEnd().split('\t')))
        val legacy = CliShellIndex.read(raw).single()
        assertEquals("T", legacy.tag)
        assertEquals("d=1", legacy.label)
        assertTrue(legacy.selected)
        val item = requireNotNull(SkydiveVirtualCore.parseShellItem(fields, 720, 1600, 1))
        assertFalse(item.enabled)
        assertFalse(item.clickable || item.editable || item.checkable || item.scrollable)
        assertEquals(328, item.rightPx - item.leftPx)
        assertEquals(368, item.bottomPx - item.topPx)
    }

    @Test fun passiveGeometryNeedsNativeTextAndNoPasswordOrChildren() {
        val cls = "android.widget.TextView"
        assertTrue(SolShellUiTree.textLeafBounds(cls, "区域：北", 0, false))
        assertTrue(SolShellUiTree.textLeafBounds(cls, "进度 10", 0, false))
        assertFalse(SolShellUiTree.textLeafBounds(cls, " ", 0, false))
        assertFalse(SolShellUiTree.textLeafBounds(cls, "区域：北", 1, false))
        assertFalse(SolShellUiTree.textLeafBounds(cls, "进度 10", 0, true))
        assertFalse(SolShellUiTree.textLeafBounds("foo.TextView", "进度 10", 0, false))
        val marker = CliTreeElements.marker(10, 2, 400, 1600)
        val fields = listOf(cls, "进度 10", "", "", "", "0", "0", "0", "0", "0",
            "0", "1", "0", "250", "375", "120704", "p=$marker", "b=16,416,344,784,0")
        val item = requireNotNull(SkydiveVirtualCore.parseShellItem(fields, 720, 1600, 1))
        assertEquals("txt", item.role)
        assertTrue(item.enabled)
        assertEquals(328, item.rightPx - item.leftPx)
    }
}
