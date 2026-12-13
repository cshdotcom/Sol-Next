package ai.sol.next.canvas.orbit

import org.junit.Assert.*
import org.junit.Test

class WallPreviewTicketTest {
    @Test fun retryChangesOnlyTheRequestedTileAndIgnoresRepeatedStaleClicks() {
        val first = WallPreviewTicket("v3", 9, 4)
        val sibling = WallPreviewTicket("v4", 10, 4)
        val next = requireNotNull(first.reconnect(first, "v3", 9, 4, false, true))
        assertEquals(1L, next.generation)
        assertTrue(next.accepts(next, "v3", 9, 4))
        assertFalse(first.accepts(next, "v3", 9, 4))
        assertNull(first.reconnect(next, "v3", 9, 4, false, true))
        assertTrue(sibling.accepts(sibling, "v4", 10, 4))
        assertEquals(0L, sibling.generation)
    }

    @Test fun callbacksRejectDisplayReuseRotationAndGridToFocusChanges() {
        val tile = WallPreviewTicket("v2", 8, 17)
        val focus = WallPreviewTicket("v2", 8, 17)
        assertFalse(tile.accepts(focus, "v2", 8, 17))
        assertNull(tile.reconnect(tile, "v3", 8, 17, false, true))
        assertNull(tile.reconnect(tile, "v2", 11, 17, false, true))
        assertNull(tile.reconnect(tile, "v2", 8, 18, false, true))
        assertNull(tile.reconnect(focus, "v2", 8, 17, false, true))
    }

    @Test fun secureContentAndNonDisplayWorkersNeverReconnect() {
        val tile = WallPreviewTicket("v1", 2, 5)
        assertNull(tile.reconnect(tile, "v1", 2, 5, true, true))
        assertNull(tile.reconnect(tile, "v1", 2, 5, false, false))
    }

    @Test fun statusTracksThePresentedFrameRatherThanGlobalGpuAttachment() {
        val oldSurface = Any()
        val freshSurface = Any()
        val fresh = WallFrameGate().attached(freshSurface)
        assertEquals(WallPreviewMode.WAITING, fresh.updated(oldSurface).presentationMode(true, true, false))
        assertEquals(WallPreviewMode.BITMAP, fresh.presentationMode(true, true, true))
        assertFalse(fresh.allowInput(true, true, true))
        val painted = fresh.updated(freshSurface)
        assertEquals(WallPreviewMode.GPU, painted.presentationMode(true, true, false))
        assertEquals(WallPreviewMode.WAITING, painted.presentationMode(true, false, true))
        assertEquals(WallPreviewMode.WAITING, painted.resized(freshSurface).presentationMode(true, true, false))
        assertEquals(WallPreviewMode.BITMAP, painted.fallback().presentationMode(false, true, true))
    }
}
