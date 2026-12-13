package ai.sol.next.canvas

import ai.sol.next.bg.SolTouchTimeline
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.collect
import org.junit.Assert.*
import org.junit.Test

class SolPointerEventsTest {
    private fun sample(n: Long) = SolPointerEvents.Request(n, 1080, 2400) {
        SolPointerEvents.tap(823, 1211)
    }
    private fun CoroutineScope.listen(id: Int, out: Channel<SolPointerEvents.Gesture>) =
        launch(start = CoroutineStart.UNDISPATCHED) { SolPointerEvents.events(id).collect { out.send(it) } }

    @Test fun onlyAttachedDisplaysReceiveAndClosingReleasesTheMailbox() = runBlocking {
        val out = Channel<SolPointerEvents.Gesture>(Channel.UNLIMITED)
        val one = listen(118, out)
        val two = listen(118, out)
        val other = listen(119, Channel(Channel.UNLIMITED))
        try {
            assertNull(SolPointerEvents.forDisplay(120))
            assertEquals(2, SolPointerEvents.visibleDisplays)
            SolPointerEvents.forDisplay(119)!!.submit(sample(1))
            SolPointerEvents.forDisplay(118)!!.submit(sample(2))
            repeat(2) { assertEquals(2L, withTimeout(2000) { out.receive() }.startMs) }
            one.cancelAndJoin()
            assertNotNull(SolPointerEvents.forDisplay(118))
            two.cancelAndJoin()
            assertNull(SolPointerEvents.forDisplay(118))
        } finally { one.cancelAndJoin(); two.cancelAndJoin(); other.cancelAndJoin() }
        assertEquals(0, SolPointerEvents.visibleDisplays)
    }

    @Test fun renderersCannotDelayOrReplayDispatchAndRejectOnlyTheirOwnRequest() = runBlocking {
        val out = Channel<SolPointerEvents.Gesture>(Channel.UNLIMITED)
        val a = listen(121, out)
        val feed = SolPointerEvents.forDisplay(121)!!
        val built = AtomicInteger()
        val first = SolPointerEvents.Request(10, 840, 1280) {
            built.incrementAndGet()
            error("overwritten preview must not run")
        }
        val last = sample(12)
        feed.submit(first)
        feed.submit(last)
        feed.reject(first)
        val second = listen(121, out)
        try {
            assertEquals(12L, withTimeout(2000) { out.receive() }.startMs)
            assertEquals(0, built.get())
            feed.reject(last)
            repeat(2) { assertTrue(withTimeout(2000) { out.receive() }.paths.isEmpty()) }
            feed.submit(sample(14))
            repeat(2) { assertEquals(14L, withTimeout(2000) { out.receive() }.startMs) }
        } finally { a.cancelAndJoin(); second.cancelAndJoin() }
    }

    @Test fun visibleTipRetainsFractionalInputPixelsWithoutQuantizingTo999() = runBlocking {
        val out = Channel<SolPointerEvents.Gesture>(Channel.UNLIMITED)
        val job = listen(122, out)
        try {
            val paths = listOf(SolTouchTimeline.Path(listOf(
                SolTouchTimeline.Point(1281.125f, 4032.625f, 0),
                SolTouchTimeline.Point(2310.375f, 517.5f, 920))))
            val event = SolPointerEvents.Request(450, 2560, 4320) { paths }
            SolPointerEvents.forDisplay(122)!!.submit(event)
            val received = withTimeout(2000) { out.receive() }
            assertSame(paths, received.paths)
            assertEquals(4320, received.height)
            assertEquals(2310.375f, received.paths.first().points.last().x, 0f)
        } finally { job.cancelAndJoin() }
    }

    @Test fun lateTapDoesNotOverwriteANewerGestureOrSurviveDisplayReset() {
        val feed = SolPointerEvents.Feed()
        val tap = feed.reserveTap()
        val gesture = sample(100)
        feed.submit(gesture)
        feed.publishTap(tap, sample(80))
        assertSame(gesture, feed.latest.value)
        val next = feed.reserveTap()
        feed.reset()
        feed.publishTap(next, sample(120))
        assertNull(feed.latest.value)
        val active = feed.reserveTap()
        feed.publishTap(active, gesture)
        assertSame(gesture,feed.latest.value)
    }

    @Test fun rapidTapDecorationDoesNotAffectLaterDragsOrSpacedTaps() {
        val policy = PointerRenderPolicy(120f)
        assertFalse(policy.rapidTap(100, true))
        assertTrue(policy.rapidTap(150, true))
        assertFalse(policy.rapidTap(210, false))
        assertFalse(policy.rapidTap(260, true))
        assertFalse(policy.rapidTap(500, true))
    }

    @Test fun tapAndPinchPreserveShellCoordinatesAndDeadlines() {
        val tap = SolPointerEvents.tap(2398, 1451).single()
        assertEquals(28L, tap.end)
        assertEquals(2398f, tap.at(0).x, 0f)
        val (a,b) = SolPointerEvents.pinch(100, 200, 40, 160, 320)
        assertEquals(0L, a.start)
        assertEquals(12L, b.start)
        assertEquals(366L, a.end)
        assertEquals(356L, b.end)
        assertEquals(2f, a.at(366).x, 0f)
        assertEquals(200f + 160 * .69f, b.at(356).y, .0001f)
    }

    @Test fun badVisualDoesNotBreakFutureSubmissions() = runBlocking {
        val out = Channel<SolPointerEvents.Gesture>(Channel.UNLIMITED)
        val job = listen(123, out)
        try {
            val feed = SolPointerEvents.forDisplay(123)!!
            feed.submit(SolPointerEvents.Request(1, 640, 960) { error("broken preview") })
            assertTrue(withTimeout(2000) { out.receive() }.paths.isEmpty())
            feed.submit(sample(2))
            assertEquals(2L, withTimeout(2000) { out.receive() }.startMs)
        } finally { job.cancelAndJoin() }
    }
}
