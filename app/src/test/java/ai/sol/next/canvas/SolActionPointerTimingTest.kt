package ai.sol.next.canvas

import ai.sol.next.bg.SolTouchTimeline.Path
import ai.sol.next.bg.SolTouchTimeline.Point
import android.os.PowerManager
import org.junit.Assert.*
import org.junit.Test

class SolActionPointerTimingTest {
    private val stroke = SolPointerStroke(Path(listOf(
        Point(10f, 20f, 150),
        Point(10f, 20f, 750),
        Point(700f, 230f, 1200),
    )))

    @Test fun delayedSecondFingerIsInvisibleUntilItsOwnDownTime() {
        assertEquals(150L, stroke.nextWake(0, false))
        assertEquals(0f, stroke.opacity(149, false), 0f)
        assertEquals(1f, stroke.opacity(150, false), 0f)
        assertEquals(0L, stroke.nextWake(150, false))
    }

    @Test fun noVsyncBetweenPressRippleAndMovementOrAfterFade() {
        assertEquals(250L, stroke.nextWake(500, false))
        assertEquals(0L, stroke.nextWake(750, false))
        assertEquals(0L, stroke.nextWake(1250, false))
        assertTrue(stroke.opacity(1500, false) in 0.01f..0.99f)
        assertEquals(Long.MAX_VALUE, stroke.nextWake(1590, false))
        assertEquals(0f, stroke.opacity(1590, false), 0f)
    }

    @Test fun reducedMotionUsesOnlyDownUpAndExpiryDeadlines() {
        assertEquals(150L, stroke.nextWake(0, true))
        assertEquals(1050L, stroke.nextWake(150, true))
        assertEquals(390L, stroke.nextWake(1200, true))
        assertEquals(1f, stroke.opacity(1589, true), 0f)
        assertEquals(Long.MAX_VALUE, stroke.nextWake(1590, true))
        assertTrue((0L..1600L).all { stroke.nextWake(it, true) > 0L })
    }

    @Test fun hotDeviceKeepsMovingTipButSkipsPulsesAndFadeWakeups() {
        val tip = PointerDetail.TIP
        assertEquals(600L, stroke.nextWake(150, false, tip))
        assertEquals(0L, stroke.nextWake(750, false, tip))
        assertEquals(0L, stroke.nextWake(1199, false, tip))
        assertEquals(390L, stroke.nextWake(1200, false, tip))
        assertEquals(Long.MAX_VALUE, stroke.nextWake(1590, false, tip))
        assertEquals(355f, stroke.tipAt(975).x, 0f)
        assertEquals(125f, stroke.tipAt(975).y, 0f)
    }

    @Test fun correctedFractionalPixelsMatchDispatchAtAnchorsAndAfterSkippedFrames() {
        val path = Path(List(1024) {
            Point(1439.75f - it, it * 2.25f, 11L * it + 70L)
        })
        val stroke = SolPointerStroke(path)
        for (t in listOf(0L, 70L, 71L, 82L, 9012L, 9000L, 11223L, 11999L) + path.points.map { it.time }) {
            val dispatched = path.at(t)
            val tip = stroke.tipAt(t)
            assertEquals(dispatched.x, tip.x, 0f)
            assertEquals(dispatched.y, tip.y, 0f)
        }
    }

    @Test fun longHoldDoesNotRescanPreviousAnchorsPerFrame() {
        var reads = 0
        val points = object : AbstractList<Point>() {
            override val size = 1024
            override fun get(index: Int): Point {
                reads++
                return Point(if (index == lastIndex) 8f else 2f, 2f, 10L * index)
            }
        }
        val stroke = SolPointerStroke(Path(points))
        assertEquals(9720L, stroke.nextWake(500, false))
        reads = 0
        for (t in 501L..600L) assertEquals(10220L - t, stroke.nextWake(t, false))
        assertEquals(0, reads)
        val tip = stroke.tipAt(10225)
        assertEquals(5f, tip.x, 0f)
        assertTrue(reads < 24)
    }

    @Test fun qualityRespondsToScreenCountRefreshRateAndThermalStatus() {
        val policy = PointerRenderPolicy(60f)
        assertEquals(PointerDetail.FULL, policy.detail(1, 1, PowerManager.THERMAL_STATUS_NONE))
        assertEquals(PointerDetail.LIGHT, policy.detail(2, 1, PowerManager.THERMAL_STATUS_NONE))
        assertEquals(PointerDetail.LIGHT, policy.detail(1, 1, PowerManager.THERMAL_STATUS_MODERATE))
        assertEquals(PointerDetail.TIP, policy.detail(1, 1, PowerManager.THERMAL_STATUS_SEVERE))
        assertEquals(PointerDetail.TIP, policy.detail(4, 2, PowerManager.THERMAL_STATUS_NONE))
        assertEquals(PointerDetail.LIGHT, PointerRenderPolicy(30f).detail(1, 1, 0))
        assertEquals(PointerDetail.FULL, PointerRenderPolicy(Float.NaN).detail(1, 1, 0))
    }

    @Test fun highRefreshUsesItsOwnFrameBudgetAndTapsRecoverWithoutVsync() {
        val policy = PointerRenderPolicy(120f)
        policy.frame(1_000_000_000L)
        policy.frame(1_016_666_666L)
        assertEquals(PointerDetail.LIGHT, policy.detail(1, 1, 0))
        assertEquals(160L, stroke.nextWake(1200, false, PointerDetail.LIGHT))
        policy.frame(1_116_666_666L)
        assertEquals(PointerDetail.TIP, policy.detail(1, 1, 0))
        repeat(4) { policy.beginGesture() }
        assertEquals(PointerDetail.FULL, policy.detail(1, 1, 0))
    }

    @Test fun missedFramesReduceDecorationAndHealthyFramesRecoverWithoutPenalizingHolds() {
        val policy = PointerRenderPolicy(60f)
        policy.frame(16_666_667L)
        policy.pause()
        policy.frame(1_000_000_000L)
        assertEquals(PointerDetail.FULL, policy.detail(1, 1, 0))
        policy.frame(1_033_333_333L)
        assertEquals(PointerDetail.LIGHT, policy.detail(1, 1, 0))
        policy.frame(1_133_333_333L)
        assertEquals(PointerDetail.TIP, policy.detail(1, 1, 0))
        repeat(32) { policy.frame(1_150_000_000L + it * 16_666_667L) }
        assertEquals(PointerDetail.FULL, policy.detail(1, 1, 0))
    }
}
