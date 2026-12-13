package ai.sol.next.vision

import android.graphics.Bitmap
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/** Small, local visual-region tracker. It never produces actions or semantic object labels. */
internal class TemporalSceneTracker {
    data class Region(val color:Int,val x:Int,val y:Int,val area:Int)
    data class Observation(val change:Float,val notes:List<String>,val reset:Boolean=false) {
        fun summary():String=if(notes.isEmpty()) "" else
            "连续画面观察（仅视觉区域，不能据此认定对象、敌我或胜负；片段标识不是可点击控件编号，不可作为操作目标）\n画面变化约 ${(change*100).toInt()}%\n"+notes.joinToString("\n")
    }
    private data class Track(val id:Int,val region:Region,val lastSeen:Long,val visible:Boolean)
    private data class State(val width:Int,val height:Int,val time:Long,val pixels:IntArray,val tracks:List<Track>)
    private val states=linkedMapOf<Pair<Int,String>,State>()
    private var serial=0
    @Synchronized fun observe(display:Int,pkg:String,width:Int,height:Int,at:Long,pixels:IntArray):Observation {
        require(pixels.size==64*36 && width>0 && height>0)
        if(pkg.isBlank())return Observation(0f,listOf("应用身份未知，未关联历史画面"),true)
        val key=display to pkg
        val otherApp=states.keys.any {it.first==display && it.second!=pkg}
        states.keys.filter {it.first==display && it.second!=pkg}.forEach(states::remove)
        var previous=states.remove(key)
        if(previous!=null && at<=previous.time) {
            states[key]=previous
            return Observation(0f,listOf("重复或过期画面，未更新时序观察"))
        }
        val invalid=previous!=null && (previous.width!=width || previous.height!=height || at-previous.time>1500)
        if(invalid)previous=null
        val sample=IntArray(pixels.size) {i->quantize(pixels[i])}
        val delta=if(previous==null)0f else sample.indices.count {sample[it]!=previous.pixels[it]}.toFloat()/sample.size
        val sceneChanged=delta>0.55f
        if(sceneChanged)previous=null
        val found=regions(sample)
        val tracks=mutableListOf<Track>()
        val remaining=previous?.tracks?.toMutableList() ?: mutableListOf()
        val notes=mutableListOf<String>()
        if(invalid || sceneChanged || otherApp)notes+="画面尺寸、应用、场景或采样间隔改变，旧关联已失效"
        for(region in found) {
            val matches=remaining.filter {old ->
                old.region.color==region.color && at-old.lastSeen<=700 &&
                    region.area.toFloat()/old.region.area in 0.5f..2f &&
                    hypot((old.region.x-region.x).toDouble(),(old.region.y-region.y).toDouble())<=220
            }.sortedBy { old -> abs(old.region.x-region.x)+abs(old.region.y-region.y)+abs(old.region.area-region.area) }
            val best=matches.firstOrNull()
            val ambiguous=best!=null && matches.getOrNull(1)?.let { second ->
                abs((abs(second.region.x-region.x)+abs(second.region.y-region.y))-
                    (abs(best.region.x-region.x)+abs(best.region.y-region.y)))<20
            }==true
            if(best==null || ambiguous) {
                val track=Track(++serial,region,at,true);tracks+=track
                notes+="视觉片段 T${track.id} 当前可见 @(${region.x},${region.y})，身份未知"
            } else {
                remaining.remove(best)
                val dx=region.x-best.region.x;val dy=region.y-best.region.y
                val direction=(if(abs(dx)<12)"" else if(dx>0)"右" else "左")+
                    (if(abs(dy)<12)"" else if(dy>0)"下" else "上")
                notes+=when {
                    !best.visible -> "视觉片段 T${best.id} 的相似区域重现 @(${region.x},${region.y})，同一对象尚未确认"
                    direction.isBlank() -> "视觉片段 T${best.id} 位置基本稳定 @(${region.x},${region.y})"
                    else -> "视觉片段 T${best.id} 关联位置向$direction 变化 (${best.region.x},${best.region.y})→(${region.x},${region.y})"
                }
                tracks+=Track(best.id,region,at,true)
            }
        }
        remaining.filter {at-it.lastSeen<=700}.forEach {
            tracks+=it.copy(visible=false)
            notes+="视觉片段 T${it.id} 暂不可见，上次 @(${it.region.x},${it.region.y})，距今 ${at-it.lastSeen}ms；可能遮挡、离开或消失"
        }
        states[key]=State(width,height,at,sample,tracks.take(20))
        while(states.size>8)states.remove(states.keys.first())
        return Observation(delta,notes.take(16),invalid || sceneChanged || otherApp)
    }
    private fun quantize(argb:Int)=((argb shr 21) and 7)*64+((argb shr 13) and 7)*8+((argb shr 5) and 7)
    private fun regions(colors:IntArray):List<Region> {
        val seen=BooleanArray(colors.size);val queue=IntArray(colors.size);val result=mutableListOf<Region>()
        for(start in colors.indices) {
            if(seen[start])continue
            val color=colors[start];var head=0;var end=1;queue[0]=start;seen[start]=true
            var sumX=0;var sumY=0;var minX=64;var maxX=0;var minY=36;var maxY=0
            while(head<end) {
                val index=queue[head++];val x=index%64;val y=index/64
                sumX+=x;sumY+=y;minX=min(minX,x);maxX=max(maxX,x);minY=min(minY,y);maxY=max(maxY,y)
                fun add(i:Int) {if(!seen[i] && colors[i]==color){seen[i]=true;queue[end++]=i}}
                if(x>0)add(index-1);if(x<63)add(index+1);if(y>0)add(index-64);if(y<35)add(index+64)
            }
            if(end in 4..300 && maxX-minX>=1 && maxY-minY>=1)
                result+=Region(color,((sumX.toDouble()/end+.5)*999/64).toInt(),((sumY.toDouble()/end+.5)*999/36).toInt(),end)
        }
        return result.sortedByDescending {it.area}.take(10)
    }
}

internal object TemporalSceneObservation {
    private val tracker=TemporalSceneTracker()
    fun describe(bitmap:Bitmap,display:Int,pkg:String,at:Long):String {
        if(bitmap.isRecycled)return ""
        return runCatching {
            val tiny=Bitmap.createScaledBitmap(bitmap,64,36,false)
            try {
                val pixels=IntArray(64*36)
                tiny.getPixels(pixels,0,64,0,0,64,36)
                tracker.observe(display,pkg,bitmap.width,bitmap.height,at,pixels).summary()
            } finally {if(tiny!==bitmap)tiny.recycle()}
        }.getOrDefault("连续画面观察暂不可用")
    }
}
