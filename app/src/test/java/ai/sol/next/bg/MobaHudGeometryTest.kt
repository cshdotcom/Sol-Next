// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import kotlin.math.abs
import kotlin.math.hypot
import org.junit.Assert.*
import org.junit.Test

class MobaHudGeometryTest {
    private class Scene(val w: Int, val h: Int, inverse: Boolean = false) {
        val data = IntArray(w * h) { if (inverse) -1 else 0xff161826.toInt() }
        private val color = if (inverse) 0xff222529.toInt() else 0xffa1cae2.toInt()
        fun ring(x: Float, y: Float, size: Float) {
            val cx = (x * w).toInt()
            val cy = (y * h).toInt()
            val radius = (size * h).toInt()
            for (j in -radius..radius) for (i in -radius..radius) {
                if (abs(hypot(i.toDouble(), j.toDouble()) - radius) <= .86 &&
                    cy + j in 0 until h && cx + i in 0 until w) data[(cy + j) * w + cx + i] = color
            }
        }
        fun detect() = MobaHudGeometry.detect(data, w, h)
    }

    @Test fun findsShiftedControlsOnWideAndNarrowPhonesWithoutReadingLabels() {
        for (h in listOf(328, 432, 480)) for (inverse in listOf(false, true)) {
            val s = Scene(768, h, inverse)
            s.ring(.166f, .718f, .132f)
            s.ring(.166f, .718f, .046f)
            s.ring(.866f, .773f, .107f)
            s.ring(.736f, .824f, .069f)
            s.ring(.804f, .582f, .069f)
            val found = requireNotNull(s.detect()) { "height=$h inverse=$inverse" }
            assertEquals(166f, found.joystick.x, 5f)
            assertEquals(718f, found.joystick.y, 5f)
            assertEquals(866f, found.attack.x, 5f)
            assertEquals(773f, found.attack.y, 5f)
            assertEquals(2, found.skills.size)
            assertEquals(736f, found.skills[0].x, 5f)
            assertEquals(582f, found.skills[1].y, 5f)
        }
    }

    @Test fun rejectsMalformedInputsAndMissingControls() {
        val s = Scene(800, 400)
        assertNull(s.detect())
        assertNull(MobaHudGeometry.detect(s.data, 400, 800))
        assertNull(MobaHudGeometry.detect(s.data, 800, 399))
        assertNull(MobaHudGeometry.detect(intArrayOf(), Int.MAX_VALUE, 5))
        s.ring(.15f, .72f, .12f)
        assertNull(s.detect())
        s.ring(.87f, .75f, .11f)
        assertNull(s.detect())
        s.ring(.75f, .79f, .07f)
        assertNull(s.detect())
        s.ring(.69f, .79f, .06f)
        assertNull(s.detect())
    }

    @Test fun rejectsIconGridsAndHighContrastNoise() {
        val s = Scene(800, 400)
        for (x in 1..9) for (y in 1..4) s.ring(x / 10f, y / 5f, .08f)
        assertNull(s.detect())
        val random = java.util.Random(817)
        for (i in s.data.indices) s.data[i] = random.nextInt() or -0x1000000
        assertNull(s.detect())
    }
}
