/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */
package ai.sol.next.os

import ai.sol.next.core.graph.MultiTouchTrack
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToLong

/**
 * Android follows each stroke at constant *pixel* arc speed. A single Path preserves shape but
 * loses holds and variable speed. Cut the entire gesture at shared time boundaries only when a
 * waypoint would drift by more than a frame. Every finger uses the same time origin.
 */
internal object AccessibilityTouchPlan {
    private const val MAX_PHASES = 24
    private const val TOLERANCE_MS = 8.0
    data class Pixel(val x:Float, val y:Float)
    data class Stroke(
        val finger:Int, val start:Long, val end:Long,
        val path:List<Pixel>, val fromPrevious:Boolean, val continues:Boolean,
    )
    data class Phase(val start:Long, val end:Long, val strokes:List<Stroke>) {
        /** Callback latency can delay a phase, but must never shorten a hold or a short finger
         * window. All fingers in this dispatch keep their original relative timing. */
        fun timing(stroke:Stroke):Timing {
            require(stroke in strokes && stroke.start>=start && stroke.end<=end)
            return Timing(stroke.start-start,stroke.end-stroke.start)
        }
    }
    data class Timing(val delayMs:Long,val durationMs:Long)
    data class Plan(val phases:List<Phase>,val maxSkewMs:Double)
    private data class Point(val time:Long,val pixel:Pixel)

    /** A continued stationary stroke can report completion as soon as DOWN is injected.
     * It still owns the pressed finger. Do not continue it until both the native receipt and
     * the requested monotonic interval have elapsed. No extra contact or movement is emitted. */
    suspend fun awaitPhase(
        durationMs:Long,now:()->Long,stillCurrent:()->Boolean,
        send:suspend (onAccepted:()->Unit)->Boolean,wait:suspend (Long)->Unit,
    ):Boolean {
        require(durationMs>0L)
        currentCoroutineContext().ensureActive()
        if(!stillCurrent())return false
        var acceptedAt:Long?=null
        val complete=send {if(acceptedAt==null)acceptedAt=now()}
        if(!complete)return false
        val accepted=acceptedAt ?: return false
        while(true) {
            currentCoroutineContext().ensureActive()
            if(!stillCurrent())return false
            val remaining=durationMs-(now()-accepted).coerceAtLeast(0L)
            if(remaining<=0L)return true
            wait(remaining)
        }
    }

    /** Preserve every supplied pixel waypoint, including both endpoints of stationary phases.
     * Only non-empty holds need another dispatch. Zero settle means release at the endpoint. */
    fun drag(points:List<Pixel>,holdMs:Long,moveMs:Long,settleMs:Long):Plan {
        require(points.size in 2..97)
        require(points.all {it.x.isFinite() && it.y.isFinite() && it.x>=0f && it.y>=0f})
        require(holdMs in 0L..3500L && moveMs in 1L..4500L && settleMs in 0L..6000L)
        val frozen=points.toList()
        // Sparse sharp turns need a native continuation boundary so a display sampling frame
        // cannot skip across the corner. Keep dense paths intact and bound callback overhead.
        val lengths=DoubleArray(frozen.size)
        for(i in 1 until frozen.size)lengths[i]=lengths[i-1]+hypot(
            (frozen[i].x-frozen[i-1].x).toDouble(),(frozen[i].y-frozen[i-1].y).toDouble())
        val corners=if(frozen.size<=16) (1 until frozen.lastIndex).filter {i->
            val ax=(frozen[i].x-frozen[i-1].x).toDouble()
            val ay=(frozen[i].y-frozen[i-1].y).toDouble()
            val bx=(frozen[i+1].x-frozen[i].x).toDouble()
            val by=(frozen[i+1].y-frozen[i].y).toDouble()
            val a=hypot(ax,ay);val b=hypot(bx,by)
            a>=6.0 && b>=6.0 && ax*bx+ay*by<=0.7071067811865476*a*b
        } else emptyList()
        var anchors=listOf(0)+corners+frozen.lastIndex
        var times=if(lengths.last()>0.0)anchors.map {(moveMs*lengths[it]/lengths.last()).roundToLong()}
            else listOf(0L,moveMs)
        val holds=(if(holdMs>0L)1 else 0)+(if(settleMs>0L)1 else 0)
        if(corners.isEmpty() || anchors.size-1+holds>8 || times.zipWithNext().any {(a,b)->b-a<16L}) {
            anchors=listOf(0,frozen.lastIndex);times=listOf(0L,moveMs)
        }
        val phases=buildList {
            if(holdMs>0L)add(Phase(0L,holdMs,listOf(Stroke(0,0L,holdMs,
                listOf(frozen.first(),frozen.first()),false,true))))
            for(i in 0 until anchors.lastIndex) {
                val start=holdMs+times[i];val end=holdMs+times[i+1]
                add(Phase(start,end,listOf(Stroke(0,start,end,
                    frozen.subList(anchors[i],anchors[i+1]+1).toList(),holdMs>0L || i>0,
                    i<anchors.lastIndex-1 || settleMs>0L))))
            }
            val moved=holdMs+moveMs
            if(settleMs>0L)add(Phase(moved,moved+settleMs,listOf(Stroke(0,moved,moved+settleMs,
                listOf(frozen.last(),frozen.last()),true,false))))
        }
        return Plan(phases,0.0)
    }

    fun build(tracks:List<MultiTouchTrack>,width:Int,height:Int):Plan {
        require(tracks.size in 1..5 && width>=2 && height>=2)
        val input=tracks.map { track->
            require(track.startMs>=0 && track.endMs<=4500 && track.startMs<track.endMs)
            require(track.points.size<=97)
            val frozen=track.copy(points=track.points.toList())
            val points=frozen.timedPoints()
            require(points.size in 2..97)
            require(points.all {it.x in 0..999 && it.y in 0..999})
            require(points.zipWithNext().all {(a,b)->a.atMs<b.atMs})
            // Both implicit and explicit endpoints are valid. Never silently discard bad timestamps.
            require(frozen.points.isEmpty() || frozen.points==points ||
                frozen.points==points.subList(1,points.lastIndex))
            frozen.copy(points=points)
        }
        fun pixel(x:Float,y:Float)=Pixel(x*(width-1)/999f,y*(height-1)/999f)
        fun sample(t:MultiTouchTrack,time:Long):Point {
            val (x,y)=t.sampleAt(time)
            return Point(time,pixel(x,y))
        }
        fun section(track:MultiTouchTrack,from:Long,to:Long):List<Point> = buildList {
            add(sample(track,from))
            for(point in track.points)if(point.atMs>from && point.atMs<to)
                add(Point(point.atMs,pixel(point.x.toFloat(),point.y.toFloat())))
            add(sample(track,to))
        }
        val cuts=sortedSetOf(0L,input.maxOf {it.endMs})
        val order=input.indices.sortedBy {input[it].startMs}
        while(true) {
            var worst=0.0
            var split=0L
            val phases=cuts.zipWithNext().map { (low,high)->
                val strokes=order.mapNotNull { index->
                    val track=input[index]
                    val from=maxOf(low,track.startMs)
                    val to=minOf(high,track.endMs)
                    if(to<=from)return@mapNotNull null
                    val section=section(track,from,to)
                    if(section.size>2) {
                        val lengths=DoubleArray(section.size)
                        for(i in 1 until section.size) {
                            val p=section[i-1].pixel
                            val q=section[i].pixel
                            lengths[i]=lengths[i-1]+hypot((q.x-p.x).toDouble(),(q.y-p.y).toDouble())
                        }
                        val distance=lengths.last()
                        if(distance>0.0)for(i in 1 until section.lastIndex) {
                            val expected=section[i].time
                            val drift=abs(from+(to-from)*lengths[i]/distance-expected)
                            if(drift>worst){worst=drift;split=expected}
                        }
                    }
                    Stroke(index,from,to,section.map {it.pixel},from>track.startMs,to<track.endMs)
                }
                Phase(low,high,strokes)
            }
            if(worst<=TOLERANCE_MS || phases.size>=MAX_PHASES) {
                check(phases.all {it.strokes.isNotEmpty()})
                return Plan(phases,worst)
            }
            check(cuts.add(split))
        }
    }
}
