package ai.sol.next.bg

import org.junit.Assert.*
import org.junit.Test

class ObservationFramesTest {
    private class Image(val text: String, var releases: Int = 0)
    private val frames = ObservationFrames<Image> { it.releases++ }

    @Test fun identicalRedrawIsReusableButOldEpochAndChangedContentAreNot() {
        frames.bind("s1", 8, 19)
        val original = Image("A")
        assertTrue(frames.retain("s1", 8, 19, original))
        val copy = frames.copy("s1", 10, 19) { Image(it.text) }
        assertEquals("A", copy?.text)
        assertNotSame(original, copy)
        assertFalse(frames.matches("s1", 7, 19))
        assertFalse(frames.matches("s1", 10, 20))
        assertFalse(frames.matches("s1", 10, 0))
        assertNull(frames.copy("s2", 10, 19) { fail("read wrong observation"); it })
        frames.clear()
        frames.clear()
        assertEquals(1, original.releases)
        assertEquals(0, copy!!.releases)
    }

    @Test fun lateCaptureCannotReplaceNewObservationEvenOnIdenticalPixels() {
        val old = Image("before")
        frames.bind("s1", 1, 7)
        assertTrue(frames.retain("s1", 1, 7, old))
        frames.bind("s2", 1, 7)
        assertEquals(1, old.releases)
        val late = Image("late")
        assertFalse(frames.retain("s1", 2, 7, late))
        assertEquals(0, late.releases)
        assertTrue(frames.retain("s2", 2, 7, Image("after")))
        assertFalse(frames.retain("s2", 2, 7, late))
        assertEquals("after", frames.copy("s2", 3, 7) { Image(it.text) }?.text)
    }

    @Test fun replacementDisplayAndInvalidatedWindowRejectOldState() {
        val replacement = ObservationFrames<Image> { it.releases++ }
        frames.bind("s5", 20, 83)
        assertFalse(replacement.matches("s5", 20, 83))
        frames.clear()
        assertFalse(frames.matches("s5", 20, 83))
        assertFalse(frames.retain("s5", 20, 83, Image("stale")))
    }

    @Test fun noPixelsCannotVerifyNewEpochOrUninitializedDisplay() {
        frames.bind("s", 0, 0)
        assertFalse(frames.matches("s", 0, 0))
        frames.bind("", 2, 5)
        assertFalse(frames.matches("", 2, 5))
        frames.bind("s", 2, 0)
        assertTrue(frames.matches("s", 2, 0))
        assertFalse(frames.matches("s", 3, 0))
    }

    @Test fun zoomUsesOriginalCaptureEpochOnlyAndDetectsSinglePixelWithSameScreenHash() {
        frames.bind("s", 1, 10)
        assertTrue(frames.retain("s", 2, 10, Image("source"), capturedEpoch = 2))
        val original = IntArray(81 * 81) { 0x123456 }
        var reads = 0
        fun matches(epoch: Long, pixels: IntArray?) = frames.sameTarget("s", epoch, 10, { true }, {
            reads++
            original
        }) { reads++; pixels }
        assertTrue(matches(2, null))
        assertEquals(0, reads)
        assertTrue(matches(3, original.copyOf()))
        assertEquals(2, reads)
        assertFalse(matches(4, original.copyOf().also { it[40 * 81 + 40]++ }))
        assertFalse(matches(5, null))
        assertFalse(matches(6, IntArray(0)))
    }

    @Test fun encodingAcrossRedrawCannotPromoteOldContentToSameFrame() {
        frames.bind("s", 1, 9)
        assertTrue(frames.retain("s", 2, 9, Image("source"), capturedEpoch = 1))
        assertFalse(frames.sameTarget("s", 2, 9, { true }, { intArrayOf(5) }) { intArrayOf(6) })
    }

    @Test fun zoomRechecksAuthorizationWindowAndObservationAfterCapture() {
        frames.bind("s", 1, 9)
        assertTrue(frames.retain("s", 1, 9, Image("source")))
        var valid = true
        fun verify(change: () -> Unit) = frames.sameTarget("s", 2, 9, { valid }, { intArrayOf(5) }) {
            change()
            intArrayOf(5)
        }
        assertFalse(verify { valid = false })
        assertFalse(verify { fail("access after revocation") })
        valid = true
        assertFalse(verify { frames.bind("other", 2, 9) })
        assertFalse(verify { fail("read an invalidated image") })
    }
}
