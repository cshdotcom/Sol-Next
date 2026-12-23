package ai.sol.next.vision

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SolVisionIncrementalTest {
    private val cachedLabel = OcrBox(
        text = "确定",
        xNorm = 500,
        yNorm = 500,
        leftNorm = 490,
        topNorm = 490,
        rightNorm = 510,
        bottomNorm = 510,
    )

    @Test fun tinyIconChangeDoesNotRetryFullFrameOcr() {
        assertFalse(
            SolVisionEngine.shouldFallbackToFullOcrAfterEmptyRegion(
                dirtyNorm = intArrayOf(100, 100, 140, 140),
                width = 1080,
                height = 2400,
                cachedBoxes = emptyList(),
            ),
        )
    }

    @Test fun smallChangedLabelCanBeRemovedWithoutFullFrameRetry() {
        assertFalse(
            SolVisionEngine.shouldFallbackToFullOcrAfterEmptyRegion(
                dirtyNorm = intArrayOf(480, 480, 520, 520),
                width = 1080,
                height = 2400,
                cachedBoxes = listOf(cachedLabel),
            ),
        )
    }

    @Test fun largeChangedRegionStillRetriesForRecognitionSafety() {
        assertTrue(
            SolVisionEngine.shouldFallbackToFullOcrAfterEmptyRegion(
                dirtyNorm = intArrayOf(0, 0, 400, 400),
                width = 1080,
                height = 2400,
                cachedBoxes = emptyList(),
            ),
        )
    }

    @Test fun existingLabelInMateriallyChangedRegionStillRetries() {
        assertTrue(
            SolVisionEngine.shouldFallbackToFullOcrAfterEmptyRegion(
                dirtyNorm = intArrayOf(400, 400, 600, 600),
                width = 1080,
                height = 2400,
                cachedBoxes = listOf(cachedLabel),
            ),
        )
    }

    @Test fun malformedDirtyBoundsUseConservativeFullRetry() {
        assertTrue(
            SolVisionEngine.shouldFallbackToFullOcrAfterEmptyRegion(
                dirtyNorm = intArrayOf(1, 2),
                width = 1080,
                height = 2400,
                cachedBoxes = emptyList(),
            ),
        )
    }
}
