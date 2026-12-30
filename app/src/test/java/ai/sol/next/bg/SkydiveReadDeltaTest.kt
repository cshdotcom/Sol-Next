// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.bg.SkydiveVirtualCore.ScreenRead
import ai.sol.next.bg.SkydiveVirtualCore.UiItem
import org.junit.Assert.*
import org.junit.Test

class SkydiveReadDeltaTest {
    private val feed = VirtualScreenFeed()
    private val ticket = feed.open("one", 1L, 1L)
    private val rows = (1..36).map { id ->
        val y = 40 + 25 * id
        UiItem(
            id, if (id % 6 == 0) "btn" else "txt", "Row $id with a unique value", "", "row$id",
            "TextView", 0, y, 400, y + 20, 500, y, 0, y, 900, y + 20,
            clickable = id % 6 == 0, editable = false, checkable = false, checked = false,
            scrollable = false, focused = false, isPassword = false, isWebView = false,
        )
    }

    private fun page(state: String, items: List<UiItem> = rows): ScreenRead = ScreenRead(
        8, "demo.chat", 720, 1600, items, false, sparse = false, stateId = state,
        formattedTree = SkydiveVirtualCore.formatStructuredTree("demo.chat", 720, 1600, items, stateId = state),
    )

    private fun seeded(first: ScreenRead = page("s1")) = SkydiveReadDelta().also {
        assertEquals(first.formattedTree, it.render("v1", feed, ticket, "3.1", first, null, null, ""))
    }

    private fun changed(id: Int = 17, change: (UiItem) -> UiItem) =
        page("s2", rows.map { if (it.id == id) change(it) else it })

    @Test fun explicitCurrentBaseProducesSmallDeltaWithOriginalIdsAndCurrentValuesOnly() {
        assertTrue("delta_from" in SkydiveVirtualCore.mcpSchema())
        val now = changed { it.copy(label = "Ready now") }
        val d = seeded()
        val text = d.render("v1", feed, ticket, "3.1", now, "s1", rows, "s1")
        assertTrue(text, "from=s1 state=s2 changed=1" in text && "changed [17] txt \"Ready now\"" in text)
        assertTrue("anchor [16]" in text && "anchor [18]" in text && "anchor [36]" in text)
        assertFalse("Row 17" in text || "Row 14" in text)
        assertTrue(text.length * 2 <= now.formattedTree.length)
        val again = page("s3", now.items)
        val stable = d.render("v1", feed, ticket, "3.1", again, "s2", now.items, "s2")
        assertTrue("changed=0" in stable)
        assertFalse("Ready now" in stable)
    }

    @Test fun absentIncorrectOrLostBaselineAndOtherSessionAlwaysReturnFull() {
        val now = page("s2")
        fun check(from: String = "s1", state: String = "s1", items: List<UiItem>? = rows,
                  slot: String = "v1", window: String = "3.1", source: VirtualScreenFeed = feed, rev: Long = ticket) {
            assertEquals(now.formattedTree, seeded().render(slot, source, rev, window, now, state, items, from))
        }
        check(from = "")
        check(from = "s0")
        check(state = "s0")
        check(items = null)
        check(items = rows.toList())
        check(slot = "v2")
        check(window = "4.1")
        check(window = "")
        check(source = VirtualScreenFeed())
        val old = seeded()
        val switched = feed.open("two", 12L, 2L)
        assertNotEquals(ticket, switched)
        assertEquals(now.formattedTree, old.render("v1", feed, switched, "3.1", now, "s1", rows, "s1"))
    }

    @Test fun identityGeometryActionTitleAndPrivacyChangesCannotDisappear() {
        val next = page("s2")
        val cases = listOf(
            next.copy(displayId = 9), next.copy(pkg = "other"), next.copy(width = 1080),
            next.copy(hasWebView = true), next.copy(hasCanvasSurface = true), next.copy(sparse = true),
            changed { it.copy(isPassword = true) }, changed { it.copy(editable = true) },
            changed { it.copy(id = 3) }, changed { it.copy(id = 100) }, changed { it.copy(nx = 501) },
            changed { it.copy(role = "ocr") }, changed { it.copy(enabled = false) },
            changed(1) { it.copy(label = "Another page") }, changed(18) { it.copy(label = "Send") },
            changed { it.copy(label = rows[14].label) }, page("s2", rows.dropLast(1)),
            page("s2", rows.reversed()), page("s2", rows.take(8)),
        )
        for (now in cases) {
            assertEquals(now.formattedTree, seeded().render("v1", feed, ticket, "3.1", now, "s1", rows, "s1"))
        }
    }

    @Test fun previouslySensitiveOrTruncatedTreeCannotSeedANewDelta() {
        val now = page("s2")
        val old = page("s1").copy(hasWebView = true)
        assertEquals(now.formattedTree, seeded(old).render("v1", feed, ticket, "3.1", now, "s1", rows, "s1"))
        val large = (1..121).map { rows.first().copy(id = it) }
        val truncated = page("s2", large)
        assertEquals(truncated.formattedTree,
            seeded(page("s1", large)).render("v1", feed, ticket, "3.1", truncated, "s1", large, "s1"))
    }
}
