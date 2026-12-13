package ai.sol.next.canvas

import kotlin.math.max
import kotlin.math.min
import kotlin.math.floor
import kotlin.math.ceil

/** Half-open pixel bounds so the preview and the flattened attachment agree at edges. */
internal data class PixelSelection(val left:Int,val top:Int,val right:Int,val bottom:Int) {
    companion object {
        fun resolve(width:Int,height:Int,viewWidth:Int,viewHeight:Int,x0:Float,y0:Float,x1:Float,y1:Float):PixelSelection? {
            if(width<=0||height<=0||viewWidth<=0||viewHeight<=0) return null
            if(!x0.isFinite()||!x1.isFinite()||!y0.isFinite()||!y1.isFinite())return null
            val sx=width.toDouble()/viewWidth
            val sy=height.toDouble()/viewHeight
            val l=floor(min(x0,x1)*sx).toInt().coerceIn(0,width)
            val t=floor(min(y0,y1)*sy).toInt().coerceIn(0,height)
            val r=ceil(max(x0,x1)*sx).toInt().coerceIn(0,width)
            val b=ceil(max(y0,y1)*sy).toInt().coerceIn(0,height)
            if(r<=l||b<=t||x0==x1||y0==y1)return null
            return PixelSelection(l,t,r,b)
        }
    }
}
