package ai.sol.next.canvas.orbit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OtaScrollThumbTest {
    private fun thumb(value: Int, maxValue: Int) = otaScrollThumb(224f, 12f, 24f, value, maxValue)

    @Test fun hiddenBeforeLayoutAndWhenNotesFit() {
        assertNull(thumb(0, Int.MAX_VALUE))
        assertNull(thumb(0, 0))
        assertNull(otaScrollThumb(24f, 12f, 24f, 0, 8))
    }

    @Test fun thumbFollowsScrollAndStaysInsideTheTrack() {
        assertEquals(OtaScrollThumb(12f, 100f), thumb(-1, 224))
        assertEquals(OtaScrollThumb(62f, 100f), thumb(112, 224))
        assertEquals(OtaScrollThumb(112f, 100f), thumb(400, 224))
    }

    @Test fun longNotesKeepAVisibleThumbEvenAtTheEnd() {
        assertEquals(OtaScrollThumb(188f, 24f), thumb(90000, 90000))
    }
}
