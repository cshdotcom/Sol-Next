// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.unit.IntSize
import org.junit.Assert.*
import org.junit.Test

class MobilePreviewFramesTest {
    @Test fun pixelChangesOnlyInvalidateDraw() {
        val updates = MobilePreviewUpdates()
        updates.publish(360, 800)
        val layout = mutableSetOf<Any>()
        val draw = mutableSetOf<Any>()
        Snapshot.observe({ layout.add(it) }, null) { assertEquals(IntSize(360, 800), updates.dimensions) }
        Snapshot.observe({ draw.add(it) }, null) { assertEquals(1, updates.revision) }
        assertTrue(layout.isNotEmpty() && draw.isNotEmpty() && layout.intersect(draw).isEmpty())
        var layouts = 0
        var draws = 0
        Snapshot.observe(null, {
            if (it in layout) layouts++
            if (it in draw) draws++
        }) {
            repeat(600) { updates.publish(360, 800) }
            assertEquals(0, layouts)
            assertEquals(600, draws)
            updates.publish(800, 360)
            assertEquals(1, layouts)
            assertEquals(601, draws)
            assertEquals(IntSize(800, 360), updates.dimensions)
        }
    }

    @Test fun aLostOrRecycledFrameClearsGeometryUntilAValidReplacement() {
        val updates = MobilePreviewUpdates()
        assertEquals(IntSize.Zero, updates.dimensions)
        for (size in listOf(IntSize.Zero, IntSize(-1, 3), IntSize(2, 0))) {
            updates.publish(360, 800)
            assertEquals(IntSize(360, 800), updates.dimensions)
            updates.publish(size.width, size.height)
            assertEquals(IntSize.Zero, updates.dimensions)
        }
    }
}
