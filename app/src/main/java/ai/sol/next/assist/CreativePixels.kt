package ai.sol.next.assist

import ai.sol.next.canvas.PixelSelection
import kotlin.math.*

/** Local, deterministic image operations. The caller's pixel buffer is always preserved. */
internal object CreativePixels {
    private fun red(p:Int)=p ushr 16 and 255
    private fun green(p:Int)=p ushr 8 and 255
    private fun blue(p:Int)=p and 255
    private fun rgb(r:Int,g:Int,b:Int)=0xff000000.toInt() or (r.coerceIn(0,255) shl 16) or
        (g.coerceIn(0,255) shl 8) or b.coerceIn(0,255)
    private fun mix(a:Int,b:Int,t:Float):Int {
        val r=red(a);val g=green(a);val v=blue(a)
        return rgb((r+(red(b)-r)*t).roundToInt(),(g+(green(b)-g)*t).roundToInt(),(v+(blue(b)-v)*t).roundToInt())
    }
    private fun lum(p:Int)=(red(p)*77+green(p)*150+blue(p)*29) ushr 8
    private fun dist(a:Int,b:Int):Int {
        val r=red(a)-red(b);val g=green(a)-green(b);val v=blue(a)-blue(b)
        return r*r+g*g+v*v
    }

    /** Remove border-connected background from the selection. Never silently substitute a rectangle. */
    fun mask(pixels:IntArray,w:Int,h:Int,box:PixelSelection,subject:Boolean):BooleanArray {
        val bw=box.right-box.left;val bh=box.bottom-box.top
        require(w>0 && h>0 && w.toLong()*h==pixels.size.toLong() && bw>=2 && bh>=2 &&
            box.left>=0 && box.top>=0 && box.right<=w && box.bottom<=h)
        val keep=BooleanArray(bw*bh){true}
        if(!subject)return keep
        fun pixel(i:Int)=pixels[(box.top+i/bw)*w+box.left+i%bw]
        val queue=IntArray(keep.size)
        var head=0;var tail=0
        val edge=IntArray(keep.size)
        fun push(i:Int,seed:Int) {
            if(keep[i]){keep[i]=false;edge[i]=seed;queue[tail++]=i}
        }
        for(x in 0 until bw) { push(x,pixel(x));val end=(bh-1)*bw+x;push(end,pixel(end)) }
        for(y in 0 until bh){val i=y*bw;push(i,pixel(i));push(i+bw-1,pixel(i+bw-1))}
        fun visit(i:Int,j:Int) {
            if(keep[j] && dist(pixel(i),pixel(j))<36*36 && dist(edge[i],pixel(j))<85*85)push(j,edge[i])
        }
        while(head<tail) {
            val i=queue[head++];val x=i%bw
            if(x>0)visit(i,i-1)
            if(x<bw-1)visit(i,i+1)
            if(i>=bw)visit(i,i-bw)
            if(i<keep.size-bw)visit(i,i+bw)
        }
        require(keep.size-tail>=maxOf(4,keep.size/500))
        return keep
    }

    /** Interpolate from the nearest horizontal and vertical boundaries, then blend the seam. */
    fun edit(pixels:IntArray,w:Int,h:Int,box:PixelSelection,subject:Boolean,move:Pair<Int,Int>?):IntArray {
        val bw=box.right-box.left;val bh=box.bottom-box.top
        val keep=mask(pixels,w,h,box,subject)
        require(keep.count{it}<pixels.size)
        val out=pixels.copyOf()
        val filled=BooleanArray(keep.size)
        fun pass(horizontal:Boolean) {
            val major=if(horizontal)bw else bh
            val minor=if(horizontal)bh else bw
            val offset=if(horizontal)box.left else box.top
            val limit=if(horizontal)w else h
            for(line in 0 until minor) {
                fun index(pos:Int)=if(horizontal)line*bw+pos else pos*bw+line
                fun point(pos:Int)=if(horizontal)(line+box.top)*w+box.left+pos else (pos+box.top)*w+box.left+line
                var x=0
                while(x<major) {
                    if(!keep[index(x)]){x++;continue}
                    val start=x
                    while(x<major && keep[index(x)])x++
                    val l=(start-1).takeIf{offset+it>=0}
                    val r=x.takeIf{offset+it<limit}
                    if(l==null && r==null)continue
                    val a=pixels[point(l ?: x)];val b=pixels[point(r ?: (start-1))]
                    for(v in start until x) {
                        val i=point(v)
                        val color=mix(a,b,(v-start+1).toFloat()/(x-start+1))
                        out[i]=if(filled[index(v)])mix(out[i],color,.5f) else color
                        filled[index(v)]=true
                    }
                }
            }
        }
        pass(true);pass(false)
        check(keep.indices.all {!keep[it] || filled[it]})
        if(move!=null) {
            val (tx,ty)=move
            require(tx in 0..w-bw && ty in 0..h-bh && (tx!=box.left || ty!=box.top))
            for(i in keep.indices)if(keep[i]) {
                val x=i%bw;val y=i/bw
                out[(ty+y)*w+tx+x]=pixels[(box.top+y)*w+box.left+x]
            }
        }
        return out
    }

    fun cartoon(pixels:IntArray,w:Int,h:Int):IntArray {
        require(w>=2 && h>=2 && w.toLong()*h==pixels.size.toLong())
        val step=maxOf(1,min(w,h)/500)
        return IntArray(pixels.size) {i->
            val x=i%w;val y=i/w;val p=pixels[i]
            val a=pixels[i-min(step,x)];val b=pixels[i+min(step,w-1-x)]
            val c=pixels[i-min(step,y)*w];val d=pixels[i+min(step,h-1-y)*w]
            val edge=abs(lum(a)-lum(b))+abs(lum(c)-lum(d))
            val l=lum(p)
            fun tone(v:Int)=((((v-l)*1.25f+l+10)/24).roundToInt()*24).coerceIn(0,255)
            val base=rgb(tone(red(p)),tone(green(p)),tone(blue(p)))
            mix(base,0xff14203b.toInt(),((edge-38)/95f).coerceIn(0f,.92f))
        }
    }

    /** Sliding intensity histogram gives a local impasto effect without a per-pixel square scan. */
    fun oil(pixels:IntArray,w:Int,h:Int):IntArray {
        require(w>=2 && h>=2 && w.toLong()*h==pixels.size.toLong())
        val radius=(min(w,h)/180).coerceIn(2,7)
        val out=IntArray(pixels.size)
        val count=IntArray(12);val r=IntArray(12);val g=IntArray(12);val b=IntArray(12)
        for(y in 0 until h) {
            count.fill(0);r.fill(0);g.fill(0);b.fill(0)
            fun column(x:Int,delta:Int) {
                if(x !in 0 until w)return
                for(yy in max(0,y-radius)..min(h-1,y+radius)) {
                    val p=pixels[yy*w+x];val bucket=lum(p)*12/256
                    count[bucket]+=delta;r[bucket]+=red(p)*delta
                    g[bucket]+=green(p)*delta;b[bucket]+=blue(p)*delta
                }
            }
            for(x in 0 until radius)column(x,1)
            for(x in 0 until w) {
                column(x-radius-1,-1);column(x+radius,1)
                var best=0
                for(k in 1..11)if(count[k]>count[best])best=k
                val n=count[best].coerceAtLeast(1)
                val p=y*w+x
                val grain=((x*43+y*79+(x*y)%17)%7)-3
                val paint=rgb(r[best]/n+grain+4,g[best]/n+grain,b[best]/n+grain-3)
                out[p]=mix(paint,pixels[p],.16f)
            }
        }
        return out
    }
}
