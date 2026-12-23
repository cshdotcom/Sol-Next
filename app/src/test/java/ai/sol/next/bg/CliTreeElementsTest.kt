// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.core.agent.UiBounds
import ai.sol.next.core.agent.UiElement
import ai.sol.next.core.agent.UiSnapshot
import org.junit.Assert.*
import org.junit.Test

class CliTreeElementsTest {
    private fun title(id: Int, x: Int, value: String, y: Int = 100) =
        UiElement(id, "text", value, bounds = UiBounds(x, y - 17, x + 100, y + 17))
    private fun button(id: Int, x: Int, y: Int = 100) =
        title(id, x, "查看", y).copy(role = "button", clickable = true)

    private val left = title(1, 40, "甲项目")
    private val first = button(2, 250)
    private val right = title(3, 530, "乙项目")
    private val second = button(4, 750)
    private val list = listOf(left, first, right, second)
    private val columns = listOf(1, 1, 2, 2)
    private fun view(items: List<UiElement> = list, groups: List<Int> = columns,
        label: (UiElement) -> String = UiElement::label) = CliScreenView(
        UiSnapshot(12, displayId = 8, pkg = "example", elements = CliTreeElements.attach(items, groups),
            qrCodes = listOf("private"), ocrSummary = "private", imageBase64 = "private"), false, label)

    @Test fun sameNamedButtonsFollowOnlyTheirOwnParentAcrossBothColumns() {
        val initial = view()
        val lines = initial.render(emptyList(), false, null, "").body.lines()
        assertTrue(lines.single { it.startsWith("#2 ") }.endsWith("""row=["甲项目"]"""))
        assertTrue(lines.single { it.startsWith("#4 ") }.endsWith("""row=["乙项目"]"""))
        val next = view(listOf(left, first, right.copy(label = "丙项目"), second))
        assertTrue(next.sameActionRow(initial, first))
        assertTrue(next.sameTarget(initial, first.id))
        assertFalse(next.sameActionRow(initial, second))
        assertFalse(next.sameTarget(initial, second.id))
        assertFalse(view(list, emptyList()).sameActionRow(initial, first))
        assertFalse(view(list, listOf(1, 2, 2, 1)).sameActionRow(initial, first))
        assertFalse(view(list, listOf(1, 2, 2, 1)).sameSearchPage(initial))
    }

    @Test fun overlappingCardsAndNewOverlaysCannotBypassTheOriginalVeto() {
        val cover = right.copy(bounds = UiBounds(260, 88, 366, 123))
        val prior = view(listOf(left, first, cover, second))
        assertFalse(view(listOf(left, first, cover.copy(label = "变更"), second)).sameActionRow(prior, first))
        val overlay = title(5, 240, "确认")
        assertFalse(view(list + overlay, columns + 0).sameActionRow(view(), first))
    }

    @Test fun fullCardIncludesOnlyVerifiedControlsAndNeverAnExternalNeighbourOrMedia() {
        val current = view { if (it.id == 1) "安全标题" else it.label }
        assertEquals(listOf(1, 2), current.groupIds(2))
        val only = current.compactCard(setOf(2, 1))!!
        assertEquals(listOf(1, 2), only.shown.elements.map { it.id })
        assertTrue("安全标题" in only.body)
        assertFalse("甲项目" in only.body || "乙项目" in only.body || "private" in only.body)
        assertTrue(only.shown.qrCodes.isEmpty() && only.shown.ocrSummary.isEmpty() && only.shown.imageBase64 == null)
        for (ids in listOf(emptySet(), setOf(1), setOf(1, 2, 3), setOf(1, 4), setOf(4, 5)))
            assertNull(current.compactCard(ids))
        assertNull(view { if (it.id == 1) "[已隐藏]" else it.label }.compactCard(setOf(1, 2)))
    }

    @Test fun directLeafMembershipIsRequiredAndOldOrMalformedRowsRemainUngrouped() {
        val marker = CliTreeElements.marker(14, 2, 110, 1000)
        val raw = List(16) { "" }
        assertTrue(marker > 0)
        assertEquals(0, CliTreeElements.marker(14, 6, 150, 1000))
        assertEquals(0, CliTreeElements.marker(14, 2, 320, 1000))
        assertEquals(0, CliTreeElements.shellMarker(raw))
        assertEquals(0, CliTreeElements.shellMarker(raw + "p=-1"))
        assertEquals(0, CliTreeElements.shellMarker(raw + "p=98765"))
        assertEquals(0, CliTreeElements.shellMarker(raw + "p=$marker" + "other"))
        assertEquals(marker, CliTreeElements.shellMarker(raw + "p=$marker"))
        assertSame(list, CliTreeElements.complete(list, listOf(marker, 0, 0, 0)))
        val marked = CliTreeElements.complete(list, listOf(marker, marker, 0, 0))
        assertEquals(listOf(1, 2), view(marked, emptyList()).groupIds(1))
        assertEquals(emptyList<Int>(), view(marked, emptyList()).groupIds(4))
    }

    @Test fun noCompactCardForAmbiguousHiddenOrUntrustedControls() {
        for (bad in listOf(left.copy(label = ""), left.copy(fromOcr = true),
                left.copy(clickable = true), left.copy(editable = true), left.copy(id = 2),
                left.copy(bounds = UiBounds(0, 0, 0, 0)))) {
            val v = view(listOf(bad, first, right, second))
            assertTrue(v.groupIds(2).isEmpty())
            assertNull(v.compactCard(setOf(1, 2)))
        }
        val ambiguous = view(list + first.copy(label = ""), columns + 0)
        assertTrue(ambiguous.groupIds(2).isEmpty())
        assertTrue(ambiguous.groupIds(1).isEmpty())
        assertFalse(ambiguous.sameActionRow(view(), first))
    }

    @Test fun shiftedTitlesRejectRecycledHandlesEvenWithoutAParent() {
        for (offset in 0..47) {
            val title = title(1, 40, "前", 100 - offset)
            val old = listOf(title, first, title(3, 40, "其他", 200 - offset), button(4, 250, 200))
            for (ids in listOf(columns, emptyList())) {
                val prior = view(old, ids)
                val updated = view(listOf(title.copy(label = "后")) + old.drop(1), ids)
                assertFalse("offset=$offset", updated.sameActionRow(prior, first))
                assertFalse("offset=$offset", updated.sameTarget(prior, 2))
                assertTrue(view(old, ids).sameActionRow(prior, first))
            }
        }
    }

    @Test fun longNamesRetainTheirDistinguishingSuffixWithoutClaimingCompactEvidence() {
        val same = "名".repeat(51) + "🌏" + "目".repeat(60)
        val v = view(listOf(left.copy(label = same + "甲"), first, right.copy(label = same + "乙"), second))
        val body = v.render(emptyList(), false, null, "").body
        assertTrue("甲" in body && "乙" in body)
        assertTrue(body.all { !it.isSurrogate() })
        assertNull(v.compactCard(setOf(1, 2)))
        assertEquals(listOf(1), v.find("甲"))
    }

    @Test fun flatColumnsNeverLabelBothActionsOrAdvertiseACard() {
        val flat = view(list, emptyList())
        val body = flat.render(emptyList(), false, null, "").body
        assertFalse(" card=[" in body || " row=[" in body)
        assertEquals(2, body.lines().count { "row_ambiguous=true" in it })
        assertFalse(view(listOf(left, first, right.copy(label = "变更"), second), emptyList())
            .sameActionRow(flat, first))
        assertTrue(flat.groupIds(first.id).isEmpty())
        val single = view(listOf(left, first, right.copy(bounds = UiBounds(30, 200, 100, 230)),
            button(4, 250, 215)), emptyList())
        assertTrue("""row=["甲项目"]""" in single.render(emptyList(), false, null, "").body)
    }

    @Test fun advertisedMembershipIsCompleteInTheRenderedPageAndFiltered() {
        val v = view()
        val full = v.render(emptyList(), false, null, "").body
        assertTrue("""card=[1,2] row=["甲项目"]""" in full)
        assertTrue("""card=[3,4] row=["乙项目"]""" in full)
        val partial = v.render(emptyList(), false, null, "", setOf(1)).body
        assertFalse("card=[1,2]" in partial)
        assertTrue("card=[3,4]" in partial)
        assertFalse("card=[1,2]" in view { if (it.id == 1) "[已隐藏]" else it.label }
            .render(emptyList(), false, null, "").body)
        val all = (0..49).flatMap { i ->
            listOf(button(i * 2 + 1, 250), title(i * 2 + 2, 40, "项目$i"))
        }
        val cut = view(all, all.indices.map { 1 + it / 2 }).render(emptyList(), false, null, "", setOf(2))
        assertTrue("truncated=true" in cut.body)
        val seen = cut.shown.elements.map { it.id }
        for (i in 0..49) {
            val pair = listOf(2 * i + 2, 2 * i + 1)
            assertEquals(seen.containsAll(pair), pair.joinToString(",", "card=[", "]") in cut.body)
        }
    }

    @Test fun onlyOneAnonymousWrapperCanCarryAnExistingContainerMarker() {
        val parent = CliTreeElements.marker(9, 2, 180, 1000)
        val via = CliTreeElements.throughWrapper(parent, 1, 80, 1000, true)
        assertTrue(via < 0)
        assertEquals(parent, CliTreeElements.leafMarker(via))
        assertEquals(0, CliTreeElements.throughWrapper(via, 1, 80, 1000, true))
        assertEquals(0, CliTreeElements.throughWrapper(parent, 2, 80, 1000, true))
        assertEquals(0, CliTreeElements.throughWrapper(parent, 1, 80, 1000, false))
        assertEquals(0, CliTreeElements.throughWrapper(parent, 1, 300, 1000, true))
        assertEquals(0, CliTreeElements.throughWrapper(0, 1, 80, 1000, true))
        assertEquals(0, CliTreeElements.shellMarker(List(16) { "" } + "p=$via"))
    }

    @Test fun passiveCompletionIsReadOnlyAndCannotCreateAnActionCard() {
        val elements = listOf(left, title(2, 240, "已完成"), right, second)
        val tree = CliTreeElements.attach(elements, columns) as CliTreeElements
        val indexed = elements.associateBy { it.id }
        val labels = elements.associate { it.id to it.label }
        assertEquals(listOf(1, 2), tree.observedGroups(indexed, labels)[1])
        assertNull(tree.groups(indexed, labels)[1])
        assertNull(tree.observedGroups(indexed, labels - 2)[1])
        assertNull(tree.observedGroups(indexed, labels + (2 to "甲项目"))[1])
        assertNull(tree.observedGroups(indexed, labels + (2 to "[已隐藏]"))[1])
        assertEquals(listOf(3, 4), tree.groups(indexed, labels)[4])
    }

    @Test fun sameEndsRetainMiddleDifferencesWithoutUsingRawTitles() {
        val prefix = "公共开头" + "图".repeat(90)
        val suffix = "盘".repeat(90)
        val v = view {
            when (it.id) {
                1 -> prefix + "东区🌏" + suffix
                3 -> prefix + "西区🌏" + suffix
                else -> it.label
            }
        }
        for (query in listOf("", "公共开头")) {
            val text = v.render(v.find(query), false, null, query).body
            assertTrue(text, "东区🌏" in text && "西区🌏" in text)
            assertFalse("甲项目" in text || "乙项目" in text)
            assertTrue("东区" in text.lines().single { it.startsWith("#2 ") })
            assertTrue("西区" in text.lines().single { it.startsWith("#4 ") })
        }
    }

    @Test fun shellPrunerAcceptsOnlyAnExactFieldOrItsExactClip() {
        val raw = "🌏".repeat(40)
        assertTrue(CliTreeElements.matchesPrunedField(raw, raw.take(72), 36))
        assertTrue(CliTreeElements.matchesPrunedField(raw, raw.take(36), 36))
        assertFalse(CliTreeElements.matchesPrunedField(raw, raw.take(34), 36))
        assertFalse(CliTreeElements.matchesPrunedField(raw, raw.take(36) + "A", 36))
        val name = "x".repeat(35) + "🌏"
        assertFalse(CliTreeElements.matchesPrunedField(name, name.take(36), 36))
    }
}
