package ai.sol.next.personal

import ai.sol.next.canvas.SolPipSizing
import org.junit.Assert.*
import org.junit.Test

class ScreenProjectionTest {
    @Test fun displayProjectionRoundTrips100000Coordinates() {
        val rnd=kotlin.random.Random(42)
        repeat(100000) {
            val w=rnd.nextInt(320,4097).toFloat()
            val h=rnd.nextInt(320,4097).toFloat()
            val cw=rnd.nextInt(140,2450).toFloat()
            val ch=rnd.nextInt(140,2450).toFloat()
            val fit=minOf(cw/w,ch/h)
            val u=rnd.nextFloat()*.998f+.001f
            val v=rnd.nextFloat()*.998f+.001f
            val point=SolPipSizing.mapViewportTouchToFraction((cw-w*fit)/2+w*fit*u,(ch-h*fit)/2+h*fit*v,w,h,cw,ch,true)
            assertNotNull(point)
            assertEquals(u,point!!.first,.00002f)
            assertEquals(v,point.second,.00002f)
        }
    }
}
