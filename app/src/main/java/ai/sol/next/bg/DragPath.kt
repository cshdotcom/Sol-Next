package ai.sol.next.bg

import kotlin.math.hypot
import kotlin.math.roundToLong
import kotlin.math.roundToInt

/** Every original vertex is mandatory. Interpolate between vertices, never across a corner. */
internal object DragPath {
    data class Stroke(val xs:IntArray,val ys:IntArray,val times:LongArray)
    fun plan(points:List<Pair<Int,Int>>,hold:Long,move:Long,settle:Long,
             evenIntervals:Boolean = false):Stroke? {
        if(points.size !in 2..1024 || hold !in 0..12000L || settle !in 0..12000L ||
            move !in 1..12000L || hold+move+settle>12000L)return null
        val path=ArrayList<Pair<Int,Int>>(points.size)
        for(point in points) if(path.lastOrNull()!=point)path.add(point)
        if(path.size==1) {
            val (x,y)=path[0]
            return Stroke(intArrayOf(x,x),intArrayOf(y,y),longArrayOf(0,hold+move+settle))
        }
        val segments=path.lastIndex
        if(segments>move)return null
        // A sampled ease-out path already encodes speed in the distance between
        // adjacent points. Distance-weighted timing would undo that deceleration.
        val distance = if (evenIntervals) null else DoubleArray(path.size).also { d ->
            for (i in 1..segments) {
                val a = path[i-1]
                val b = path[i]
                d[i] = d[i-1] + hypot(b.first.toDouble()-a.first, b.second.toDouble()-a.second)
            }
        }
        // Some widgets estimate fling velocity from MOVE events only. A long
        // gap between the final movement and UP can leave a stale velocity.
        val tail = when {
            settle <= 0 -> 0
            evenIntervals -> minOf(8, settle.toInt())
            else -> 1
        }
        val n=path.size+(if(hold>0)1 else 0)+tail
        if(n>1024)return null
        val xs=IntArray(n)
        val ys=IntArray(n)
        val times=LongArray(n)
        var index=0
        fun add(i:Int,t:Long) {
            xs[index]=path[i].first
            ys[index]=path[i].second
            times[index++]=t
        }
        if(hold>0)add(0,0)
        add(0,hold)
        for(i in 1 until segments) {
            val at = if (distance == null) (move*i + segments/2)/segments
                else (move*distance[i]/distance.last()).roundToLong()
            add(i,(hold+at).coerceIn(times[index-1]+1,hold+move-(segments-i)))
        }
        add(segments,hold+move)
        for (i in 1..tail) add(segments, hold + move + settle * i / tail)
        return Stroke(xs,ys,times)
    }
    fun interpolate(stroke:Stroke):Stroke {
        val xs=ArrayList<Int>()
        val ys=ArrayList<Int>()
        val ts=ArrayList<Long>()
        for(i in 0 until stroke.times.lastIndex) {
            val elapsed=stroke.times[i+1]-stroke.times[i]
            val dx=stroke.xs[i+1]-stroke.xs[i]
            val dy=stroke.ys[i+1]-stroke.ys[i]
            val count=if(dx==0 && dy==0)1 else ((elapsed+7)/8).toInt()
            for(step in 0 until count) {
                val dt=elapsed*step/count
                val ratio=dt.toDouble()/elapsed
                xs.add((stroke.xs[i]+dx*ratio).roundToInt())
                ys.add((stroke.ys[i]+dy*ratio).roundToInt())
                ts.add(stroke.times[i]+dt)
            }
        }
        xs.add(stroke.xs.last());ys.add(stroke.ys.last());ts.add(stroke.times.last())
        return Stroke(xs.toIntArray(),ys.toIntArray(),ts.toLongArray())
    }
}

/**
 * One scheduled callback per contiguous run of MOVE packets. Down/up, pointer-set changes
 * and cancellations always form barriers. Coalescing only happens while the executor is busy.
 */
internal class LiveFrameQueue(private val executor:java.util.concurrent.Executor) {
    private class Slot(val surface:Any,val ids:IntArray,val rotation:Int,val generation:Long,var send:()->Unit)
    private var tail:Slot?=null

    @Synchronized fun offer(surface:Any,ids:IntArray,rotation:Int,movesOnly:Boolean,generation:Long=0L,send:()->Unit):Boolean {
        val last=tail
        if(movesOnly && last!=null && last.surface===surface && last.rotation==rotation &&
            last.generation==generation && ids.contentEquals(last.ids)) {
            last.send=send
            return true
        }
        val item=Slot(surface,ids,rotation,generation,send)
        tail=if(movesOnly)item else null
        return try {
            executor.execute {
                val dispatch=synchronized(this@LiveFrameQueue) {
                    if(tail===item)tail=null
                    item.send
                }
                dispatch()
            }
            true
        }catch(_:java.util.concurrent.RejectedExecutionException) {
            if(tail===item)tail=null
            false
        }
    }
}
