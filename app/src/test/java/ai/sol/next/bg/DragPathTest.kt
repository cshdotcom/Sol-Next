package ai.sol.next.bg

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.Executor

class DragPathTest {
    @Test fun allCornersArePreservedAndNoExtraHoldIsAdded() {
        val corners=listOf(10 to 20, 10 to 1210, 12 to 1210, 12 to 35,1100 to 35)
        val path=checkNotNull(DragPath.plan(corners,640,200,0))
        for(samples in listOf(path,DragPath.interpolate(path))) {
            assertEquals(0L,samples.times.first())
            assertEquals(840L,samples.times.last())
            val firstMotion=samples.times.indexOfFirst { it>640 }
            assertEquals(640L,samples.times[firstMotion-1])
            assertTrue((0 until firstMotion).all {samples.xs[it]==10 && samples.ys[it]==20})
            assertTrue(samples.times.asList().zipWithNext().all {(a,b)->a<b})
            val positions=samples.xs.zip(samples.ys)
            for(corner in corners)assertTrue(corner in positions)
        }
    }
    @Test fun longStationaryHoldsAndUnrepresentablePaths() {
        val still=listOf(77 to 124,77 to 124)
        val p=checkNotNull(DragPath.plan(still,1000,100,10900))
        assertArrayEquals(longArrayOf(0,12000),p.times)
        assertArrayEquals(intArrayOf(77,77),p.xs)
        assertNull(DragPath.plan(still,12000,30,0))
        assertNull(DragPath.plan((0..20).map{it to it},0,12,0))
        val trace=checkNotNull(DragPath.plan((0..399).map{it to it*2},520,800,68))
        assertEquals(402,trace.times.size)
        assertEquals(1388L,trace.times.last())
    }
    @Test fun overlappingMovesCoalesceWithoutLosingPressAndReleaseBoundaries() {
        val work=ArrayList<Runnable>()
        val queue=LiveFrameQueue(Executor{work.add(it)})
        val view=Any()
        val log=mutableListOf<String>()
        fun post(name:String,move:Boolean=true,ids:IntArray=intArrayOf(1),rotation:Int=0) {
            assertTrue(queue.offer(view,ids,rotation,move){log+=name})
        }
        post("down",false)
        repeat(500) {post("a"+it)}
        post("down2",false)
        repeat(500){post("b"+it,true,intArrayOf(1,2))}
        post("up2",false)
        post("last")
        post("changed",rotation=1)
        post("cancel",false)
        assertEquals(8,work.size)
        work.forEach{it.run()}
        assertEquals(listOf("down","a499","down2","b499","up2","last","changed","cancel"),log)
        post("new");work.last().run()
        assertEquals("new",log.last())
    }
}
