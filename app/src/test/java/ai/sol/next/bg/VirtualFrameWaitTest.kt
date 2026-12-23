package ai.sol.next.bg

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VirtualFrameWaitTest {
    @Test fun foregroundRetryDebouncesBurstsAndWakesOnNewFrame() = runTest {
        val seq = MutableStateFlow(1L)
        suspend fun retry(budget: Long, observed: Long): Long {
            val start = testScheduler.currentTime
            VirtualFrameWait(budget) { testScheduler.currentTime }.awaitForegroundRetry(seq, observed)
            return testScheduler.currentTime - start
        }
        assertEquals(40L, retry(100, 0))
        launch { delay(54); seq.value++ }
        assertEquals(54L, retry(100, 1))
        assertEquals(100L, retry(100, 2))
        assertEquals(17L, retry(17, 2))
        assertEquals(0L, retry(0, 2))
    }

    @Test fun paintRetryWakesOnProducerPublicationAndDebouncesBursts() = runTest {
        val seq = MutableStateFlow(2L)
        val wait = VirtualFrameWait(100L) { testScheduler.currentTime }
        wait.awaitPaintRetry(seq, 1L, 0L)
        assertEquals(8L, testScheduler.currentTime)
        launch { delay(17L); seq.value++ }
        wait.awaitPaintRetry(seq, 2L, 0L)
        assertEquals(25L, testScheduler.currentTime)
        wait.awaitPaintRetry(seq, 3L, 0L)
        assertEquals(57L, testScheduler.currentTime)
    }

    @Test fun staticLaunchRechecksAtSplashBoundaryAndNeverResetsDeadline() = runTest {
        val seq = MutableStateFlow(1L)
        val wait = VirtualFrameWait(215L) { testScheduler.currentTime }
        val frames = SlotLaunchFrames(0L, false, 2L)
        while (frames.splashRemaining(testScheduler.currentTime) > 0L) {
            wait.awaitPaintRetry(seq, 1L, frames.splashRemaining(testScheduler.currentTime))
        }
        assertEquals(200L, testScheduler.currentTime)
        wait.awaitPaintRetry(seq, 1L, 0L)
        wait.awaitPaintRetry(seq, 1L, 0L)
        assertEquals(215L, testScheduler.currentTime)
    }

    @Test fun accessibilityMotionAndSignatureSpendOneBudget() = runTest {
        val wait = VirtualFrameWait(360L) { testScheduler.currentTime }
        delay(wait.untilElapsed(120L))
        delay(wait.untilElapsed(240L))
        assertEquals(120L, wait.remaining(140L))
        assertFalse(wait.await(MutableStateFlow(0L), 140L) { false })
        assertEquals(360L, testScheduler.currentTime)
        assertEquals(0L, wait.remaining())
    }

    @Test fun drainPublicationBetweenCheckAndSubscriptionIsNotMissed() = runTest {
        val seq = MutableStateFlow(0L)
        val wait = VirtualFrameWait(450L) { testScheduler.currentTime }
        assertTrue(wait.await(seq) {
            val visible = seq.value
            if (visible == 0L) seq.value = 1L
            visible > 0L
        })
        assertEquals(0L, testScheduler.currentTime)
    }

    @Test fun ignoresInvalidFramesAndWakesOnFirstGenuineFrame() = runTest {
        val seq = MutableStateFlow(0L)
        val wait = VirtualFrameWait(450L) { testScheduler.currentTime }
        launch {
            delay(12L)
            seq.value = 1L
            delay(30L)
            seq.value = 2L
        }
        assertTrue(wait.await(seq, 300L) { seq.value == 2L })
        assertEquals(42L, testScheduler.currentTime)
    }

    @Test fun wakeAndRetryCannotResetTimeoutOrResurrectAStaleFrame() = runTest {
        val seq = MutableStateFlow(0L)
        val wait = VirtualFrameWait(450L) { testScheduler.currentTime }
        assertFalse(wait.await(seq, wait.untilElapsed(300L)) { false })
        delay(110L)
        assertFalse(wait.await(seq) { false })
        assertEquals(450L, testScheduler.currentTime)
        assertFalse(wait.await(seq) { false })
        assertEquals(450L, testScheduler.currentTime)
    }

    @Test fun noStrictSuccessWithoutDeltaOrOnUnavailableScreen() {
        fun fresh(active: Boolean = true, ms: Long = 155L, hash: Long = 7L, strict: Boolean = true) =
            VirtualFrameWait.fresh(active, ms, 100L, 200L - ms, 80L, strict, 9L, hash)
        assertTrue(fresh())
        assertFalse(fresh(active = false))
        assertFalse(fresh(hash = 9L))
        assertFalse(fresh(hash = 0L))
        assertFalse(fresh(ms = 98L))
        assertFalse(fresh(ms = 110L))
        assertTrue(fresh(hash = 9L, strict = false))
    }

    @Test fun aBlockedProbeDoesNotBuildAQueueOrOutliveClose() = runTest {
        val probes = VirtualFrameProbe(StandardTestDispatcher(testScheduler))
        var starts = 0
        val first = checkNotNull(probes.start { ++starts })
        repeat(10) { assertNull(probes.start { ++starts }) }
        assertEquals(1, first.await())
        val next = checkNotNull(probes.start { ++starts })
        probes.close()
        next.join()
        assertTrue(next.isCancelled)
        assertNull(probes.start { ++starts })
        assertEquals(1, starts)
    }

    @Test fun cancellingObservationNeverFallsThroughToRecovery() = runTest {
        val wait = VirtualFrameWait(450L) { testScheduler.currentTime }
        var recovery = false
        val observer = async {
            if (!wait.await(MutableStateFlow(0L), 300L) { false }) recovery = true
        }
        delay(15L)
        observer.cancel()
        observer.join()
        assertFalse(recovery)
        assertEquals(15L, testScheduler.currentTime)
    }
}
