// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import org.junit.Assert.*
import org.junit.Test

class MobileTabsTest {
    private val scheduled = ArrayDeque<Runnable>()
    private val commits = mutableListOf<List<MobileTabRegistry.Entry<String>>>()
    private fun document() = MobileTabRegistry<String>({ scheduled.addLast(it) }, { commits.add(it) })

    @Test fun sameTurnReopenRetiresTheOldSenderAndPreservesOtherViews() {
        val tabs = document()
        tabs.add("a", "first")
        tabs.add("b", "keep")
        assertEquals(1, scheduled.size)
        scheduled.removeFirst().run()
        val (old, keep) = commits.single()
        tabs.close("a")
        assertFalse(tabs.owns(old))
        tabs.add("a", "second")
        assertFalse(tabs.owns(old))
        assertEquals(1, scheduled.size)
        scheduled.removeFirst().run()
        val (kept, fresh) = commits.last()
        assertSame(keep, kept)
        assertNotEquals(old.generation, fresh.generation)
        assertTrue(tabs.owns(fresh))
        assertEquals("first", commits.first().first().page)
        assertEquals("second", fresh.page)
    }

    @Test fun reconnectInvalidatesPendingChangesAndRepeatedIds() {
        val old = document()
        old.add("same", "old")
        val stale = checkNotNull(old["same"])
        old.dispose()
        old.add("late", "ignored")
        val current = document()
        current.add("same", "current")
        while (scheduled.isNotEmpty()) scheduled.removeFirst().run()
        val live = commits.single().single()
        assertNull(old["late"])
        assertFalse(old.owns(stale))
        assertFalse(current.owns(stale))
        assertNotEquals(stale.generation, live.generation)
        assertEquals("current", live.page)
    }

    @Test fun rapidTabChangesOnlyPublishTheFinalOrder() {
        val tabs = document()
        repeat(500) {
            tabs.add("tmp", "never mounted")
            tabs.close("tmp")
        }
        tabs.add("kept", "live")
        scheduled.removeFirst().run()
        assertTrue(scheduled.isEmpty())
        assertEquals("live", commits.single().single().page)
    }

    @Test fun keyboardResizeClampsTheViewportAndHidesInvalidRectangles() {
        assertEquals(MobileTabBounds(0f, .1f, 1f, .8f), MobileTabBounds.visible(-1.0, .1, 2.0, .8))
        assertNull(MobileTabBounds.visible(0.0, .6, 1.0, .6))
        assertNull(MobileTabBounds.visible(1.0, .1, 0.0, .8))
        assertNull(MobileTabBounds.visible(0.0, Double.NaN, 1.0, .8))
    }
}
