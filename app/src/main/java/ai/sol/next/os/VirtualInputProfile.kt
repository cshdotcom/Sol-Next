package ai.sol.next.os

import ai.sol.next.core.agent.TouchFit
import kotlin.math.hypot
import kotlin.math.roundToInt

/** Device + account + upright render/input geometry + injection family.
 * Android can recycle a virtual display id, so it is never the persistent identity. */
internal class VirtualInputProfile(private val store:TouchCalibration,private val dpi:Int) {
    enum class Kind { TAP, PATH, MULTI }
    @Volatile private var testing=false
    @Volatile private var trial:TouchFit.Report?=null
    fun test(candidate:TouchFit.Report?) { trial=candidate;testing=true }
    fun original(){testing=false;trial=null}
    fun key(width:Int,height:Int,rotation:Int,kind:Kind)=
        store.key(-2,width,height,rotation,"vd-v2-$dpi-"+kind.name)

    class Map internal constructor(private val fit:TouchFit.Report,val width:Int,val height:Int,val cap:Float) {
        fun point(x:Float,y:Float):Pair<Float,Float> {
            val p=TouchFit.correct(fit,x,y)
            if(!p.first.isFinite() || !p.second.isFinite() || p.first !in 0f..(width-1f) ||
                p.second !in 0f..(height-1f) || hypot(p.first-x,p.second-y)>cap)return x to y
            return p
        }
        fun pixels(x:Int,y:Int)=point(x.toFloat(),y.toFloat()).let{it.first.roundToInt() to it.second.roundToInt()}
    }
    fun map(width:Int,height:Int,rotation:Int,kind:Kind):Map? {
        val fit=if(testing) {
            trial
        } else {
            store.active(key(width,height,rotation,kind))
                ?: when(kind) {
                    Kind.TAP -> null
                    Kind.PATH -> store.active(key(width,height,rotation,Kind.TAP))
                    Kind.MULTI -> store.active(key(width,height,rotation,Kind.PATH))
                        ?: store.active(key(width,height,rotation,Kind.TAP))
                }
        }
        if(fit==null || !fit.accepted || width<=1 || height<=1)return null
        return Map(fit,width,height,TouchAdaptationPolicy.virtualMaxShiftPx(dpi))
    }
}
