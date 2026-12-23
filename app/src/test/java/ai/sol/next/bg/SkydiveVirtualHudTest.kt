package ai.sol.next.bg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class SkydiveVirtualHudTest {
    @Test
    fun annotationOnlyInvalidatesItsDisplayOverlay() {
        val firstDisplay = nextDisplayId.incrementAndGet()
        val secondDisplay = nextDisplayId.incrementAndGet()
        val firstVersion = SkydiveVirtualHud.versionFor(firstDisplay)
        val secondVersion = SkydiveVirtualHud.versionFor(secondDisplay)
        val secondBefore = secondVersion.value

        try {
            SkydiveVirtualHud.emitStatusAt(firstDisplay, "正在点按", 2_800L, now = 10_000L)

            assertNotEquals(0L, firstVersion.value)
            assertEquals("An unrelated virtual screen must not restart its HUD animation", secondBefore, secondVersion.value)
        } finally {
            SkydiveVirtualHud.clear(firstDisplay)
            SkydiveVirtualHud.clear(secondDisplay)
        }
    }

    companion object {
        private val nextDisplayId = AtomicInteger(20_000)
    }
}
