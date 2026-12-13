package ai.sol.next.core.agent

import org.junit.Assert.*
import org.junit.Test

class GameFrameWindowTest {
    @Test fun earlyUnchangedFramesDoNotConsumeTheObservationDeadline() {
        val window = GameFrameWindow(7, 1000, 20)
        val times = listOf(1001L, 1002L, 1003L, 1016L, 1033L, 1050L, 1066L, 1083L, 1100L)
        var accepted = 0
        for ((index, time) in times.withIndex()) {
            assertTrue(window.accept(7, 21L + index, time, time))
            accepted++
            if (time == 1100L) break // Actual target reaction arrives after several unrelated VFX frames.
            assertTrue(window.remainingMs(time) > 0L)
        }
        assertEquals(9, accepted)
        assertEquals(50L, window.remainingMs(1100))
        assertEquals(0L, window.remainingMs(1150))
    }

    @Test fun ignoresDuplicatesWrongDisplayAndFramesPredatingTheAction() {
        val window = GameFrameWindow(7, 1000, 20)
        assertFalse(window.accept(8, 21, 1001, 1001))
        assertFalse(window.accept(7, 21, 999, 1001))
        assertFalse(window.accept(7, 21, 1002, 1001))
        assertTrue(window.accept(7, 21, 1001, 1001))
        assertFalse(window.accept(7, 21, 1001, 1002))
        assertFalse(window.accept(7, 20, 1003, 1003))
        assertFalse(window.accept(7, 22, 1151, 1151))
    }

    @Test fun predictiveInputExpiresWhenFramesFreezeAndRecoversOnFreshFrame() {
        assertFalse(GameFrameWindow.mayContinue(0, 1000))
        assertTrue(GameFrameWindow.mayContinue(1000, 1150))
        assertFalse(GameFrameWindow.mayContinue(1000, 1151))
        assertFalse(GameFrameWindow.mayContinue(2000, 1000))
        assertTrue(GameFrameWindow.mayContinue(2000, 2000))
        repeat(100_000) { tick ->
            assertEquals(tick <= 150, GameFrameWindow.mayContinue(1000, 1000L + tick))
        }
    }

    @Test fun recordedHighRefreshTracesCompareEarlyBudgetWithTimedObservation() {
        data class Frame(val at:Long,val epoch:Long,val effect:Boolean)
        var legacyMisses=0
        var admitted=0
        var latency=0L
        for (hz in listOf(60,90,120,144,240)) {
            for (responseMs in listOf(30L,60L,100L)) {
                val interval=1000.0/hz
                val frames=(1..(150.0/interval).toInt()).map { n ->
                    val at=(n*interval).toLong()
                    Frame(at,n.toLong(),at>=responseMs)
                }
                val legacy=frames.take(3).firstOrNull { it.effect }
                if(legacy==null)legacyMisses++
                val window=GameFrameWindow(2,1000,0)
                val first=frames.first { frame ->
                    window.accept(2,frame.epoch,1000+frame.at,1000+frame.at) && frame.effect
                }
                assertTrue(first.at>=responseMs)
                assertTrue(first.at-responseMs <= interval.toLong()+1L)
                admitted++
                latency+=first.at
            }
        }
        assertEquals(13,legacyMisses)
        assertEquals(15,admitted)
        println("GAME_FRAME_TRACE cases=$admitted legacyMisses=$legacyMisses timedMisses=0 totalDetectedLatencyMs=$latency")
    }
}
