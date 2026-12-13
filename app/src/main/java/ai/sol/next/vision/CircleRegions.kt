/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */
package ai.sol.next.vision

import kotlin.math.*

/** Rectangles use half-open edges in the sampled raster throughout, including when projecting to the source. */
internal data class CircleBox(val left:Int,val top:Int,val right:Int,val bottom:Int) {
    val w get()=right-left
    val h get()=bottom-top
    val area get()=w*h
    val x get()=(left+right)/2.0
    val y get()=(top+bottom)/2.0
    fun intersection(b:CircleBox)=(min(right,b.right)-max(left,b.left)).coerceAtLeast(0)*
        (min(bottom,b.bottom)-max(top,b.top)).coerceAtLeast(0)
    fun similar(b:CircleBox):Boolean {
        val intersect=intersection(b)
        return intersect>0 && (intersect>=.58*(area+b.area-intersect) ||
            (intersect>=.88*min(area,b.area) && min(area,b.area)>=.35*max(area,b.area)))
    }
    fun project(fromW:Int,fromH:Int,toW:Int,toH:Int):CircleBox {
        fun edge(value:Int,from:Int,to:Int,roundUp:Boolean)=
            ((value.toLong().coerceIn(0,from.toLong())*to+if(roundUp)from-1L else 0L)/from).toInt()
        return CircleBox(edge(left,fromW,toW,false),edge(top,fromH,toH,false),
            edge(right,fromW,toW,true),edge(bottom,fromH,toH,true))
    }
}
internal data class CircleRegion(val box:CircleBox,val pixels:Int) {
    val fill get()=pixels.toDouble()/box.area
}

internal class CircleRaster(val width:Int,val height:Int,private val pixels:IntArray) {
    init { require(width in 1..1024 && height in 1..1024 && pixels.size==width*height) }
    private val masks=mutableMapOf<CircleColor?,BooleanArray>()
    private fun matches(pixel:Int,target:CircleColor):Boolean {
        if(pixel ushr 24 < 110) return false
        val r=pixel shr 16 and 255
        val g=pixel shr 8 and 255
        val b=pixel and 255
        val v=max(r,max(g,b))
        val d=v-min(r,min(g,b))
        val s=if(v==0)0 else d*255/v
        if(target==CircleColor.BLACK) return v<56 && (d<24 || v<24)
        if(target==CircleColor.GRAY) return v in 49..218 && s<48
        if(target==CircleColor.WHITE) return v>=210 && s<=42
        if(d<20 || s<52 || v<42) return false
        val hue=when(v) {
            r -> (60*(g-b)/d+360)%360
            g -> 120+60*(b-r)/d
            else -> 240+60*(r-g)/d
        }
        return when(target) {
            CircleColor.RED -> (hue<16 || hue>=345) && (s>=115 || v<190)
            CircleColor.ORANGE -> hue in 15..40 && v>=140 && s>=84
            CircleColor.GOLD -> hue in 31..57 && s>=98 && v>=109
            CircleColor.YELLOW -> hue in 39..70 && v>=106
            CircleColor.GREEN -> hue in 71..163
            CircleColor.CYAN -> hue in 164..198
            CircleColor.BLUE -> hue in 195..254
            CircleColor.PURPLE -> hue in 255..310
            CircleColor.PINK -> (hue in 310..353 || hue<13 && s<142) && v>145
            CircleColor.BROWN -> hue in 9..43 && v in 42..167 && s>77
            else -> false
        }
    }
    /** A uniform border is evidence for a contrasting foreground. On cluttered photos abstain. */
    private fun foreground():BooleanArray {
        val mask=BooleanArray(pixels.size)
        val edge=pixels.indices.filter { it<width || it>=pixels.size-width || it%width==0 || it%width==width-1 }
        if(edge.count {pixels[it] ushr 24<110}>=edge.size*.8) return BooleanArray(pixels.size){ pixels[it] ushr 24>=110 }
        fun median(shift:Int)=edge.map { pixels[it] shr shift and 255 }.sorted()[edge.size/2]
        val r=median(16);val g=median(8);val b=median(0)
        fun diff(i:Int):Int {
            val rgb=pixels[i]
            return abs((rgb shr 16 and 255)-r)+abs((rgb shr 8 and 255)-g)+abs((rgb and 255)-b)
        }
        if(edge.count {diff(it)<74} < edge.size*.70)return mask
        for(i in pixels.indices) mask[i]=pixels[i] ushr 24>=110 && diff(i)>115
        return mask
    }
    private fun mask(color:CircleColor?):BooleanArray=masks.getOrPut(color) {
        if(color==null) foreground() else BooleanArray(pixels.size){matches(pixels[it],color)}
    }
    fun share(box:CircleBox,color:CircleColor):Double {
        if(box.w<=0 || box.h<=0) return 0.0
        val bits=mask(color)
        var count=0
        for(y in box.top until box.bottom) for(x in box.left until box.right) if(bits[y*width+x])count++
        return count.toDouble()/box.area
    }

    /** Eight-neighbour components. Bounds are tight to observed pixels, without guessed padding. */
    private val segmented=mutableMapOf<CircleColor?,List<CircleRegion>>()
    fun regions(color:CircleColor?)=segmented.getOrPut(color){segment(color)}
    private fun segment(color:CircleColor?):List<CircleRegion> {
        val bits=mask(color)
        val area=pixels.size
        val visit=BooleanArray(area)
        val queue=IntArray(area)
        val regions=ArrayList<CircleRegion>()
        val minimum=max(6,area/2500)
        for(seed in bits.indices) {
            if(visit[seed] || !bits[seed])continue
            var left=width;var top=height;var right=0;var bottom=0
            var head=0;var tail=1
            queue[0]=seed;visit[seed]=true
            while(head<tail) {
                val i=queue[head++];val x=i%width;val y=i/width
                left=min(left,x);top=min(top,y);right=max(right,x+1);bottom=max(bottom,y+1)
                for(yy in max(0,y-1)..min(height-1,y+1))for(xx in max(0,x-1)..min(width-1,x+1)) {
                    val j=yy*width+xx
                    if(!visit[j] && bits[j]){visit[j]=true;queue[tail++]=j}
                }
            }
            val box=CircleBox(left,top,right,bottom)
            if(tail<minimum || box.w<3 || box.h<3 || tail>area*.84 || box.area>area*.93)continue
            if(tail<box.area*.065 || max(box.w,box.h)>min(box.w,box.h)*18)continue
            val borders=listOf(left==0,top==0,right==width,bottom==height).count{it}
            if(borders>=3 && tail>area*.27) continue
            regions+=CircleRegion(box,tail)
        }
        return regions.sortedByDescending {it.pixels}.take(48)
    }
}
