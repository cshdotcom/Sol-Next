package ai.sol.next.vision

/** A display generation and a current raster own each reusable recognition result. */
internal class FrameRecognition<T:Any>(private val capacity:Int=16,private val usable:(T)->Boolean={true}) {
    data class Ticket(val display:Int,val generation:Long,val revision:Long,val frame:String) {
        val key get()="display:$display/$generation/$revision"
    }
    private class State<T>(val generation:Long,var revision:Long,var frame:String,var cachedFrame:String="",var value:T?=null)
    private var sequence=0L
    private val displays=LinkedHashMap<Int,State<T>>(16,.75f,true)
    @Synchronized fun begin(display:Int,frame:String):Ticket {
        val state=displays.getOrPut(display){State(++sequence,++sequence,frame)}
        if(state.frame!=frame){state.frame=frame;state.revision=++sequence}
        while(displays.size>capacity)displays.remove(displays.keys.first())
        return Ticket(display,state.generation,state.revision,frame)
    }
    @Synchronized fun current(t:Ticket):Boolean {
        val s=displays[t.display] ?: return false
        return s.generation==t.generation && s.revision==t.revision && s.frame==t.frame
    }
    @Synchronized fun cached(t:Ticket):T?=if(current(t))displays[t.display]?.takeIf{it.cachedFrame==t.frame}?.value else null
    @Synchronized fun previous(t:Ticket):T?=if(current(t))displays[t.display]?.value else null
    @Synchronized fun publish(t:Ticket,value:T?) {
        if(!current(t))return
        val s=displays.getValue(t.display)
        s.value=value?.takeIf(usable);s.cachedFrame=if(s.value==null)"" else t.frame
    }
    @Synchronized fun clear(display:Int){displays.remove(display)}
    @Synchronized fun clear(){displays.clear()}
}
