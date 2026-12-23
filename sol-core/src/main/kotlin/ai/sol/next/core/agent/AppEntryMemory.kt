package ai.sol.next.core.agent

import kotlinx.serialization.Serializable
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

/** Reuses previously verified entrances only inside the same app version and complete native layout. */
class AppEntryMemory(private val changed:()->Unit={}) {
    @Serializable data class Entry(val app:String,val version:String,val layout:String,val operation:String,
        val target:String,val successes:Int,val verifiedAtMs:Long)
    @Serializable data class State(val version:Int=1,val entries:List<Entry> = emptyList())
    class Ticket internal constructor(internal val entry:Entry) {internal val recorded=AtomicBoolean(false)}
    private val entries=LinkedHashMap<String,Entry>()
    private fun key(e:Entry)=listOf(e.app,e.version,e.layout,e.operation,e.target).joinToString("|")
    @Synchronized fun export()=State(entries=entries.values.toList())
    @Synchronized fun restore(state:State) {
        entries.clear()
        if(state.version!=1)return
        for(e in state.entries.takeLast(512))if(listOf(e.app,e.version,e.layout,e.operation,e.target).all {it.matches(Regex("[a-f0-9]{64}"))} &&
            e.successes in 1..64 && e.verifiedAtMs>0)entries[key(e)]=e
    }
    fun context(packageName:String,version:String,experience:ScreenExperience?=null):Context? =
        if(packageName.isBlank() || version.isBlank()) null else Context(this,packageName,digest(version),experience)
    class Context internal constructor(private val memory:AppEntryMemory,private val pkg:String,private val version:String,
                                       val experience:ScreenExperience?) {
        private val appKey=digest(pkg)
        private var previousFrame:UiSnapshot?=null
        private var previousLayout=""
        @Synchronized private fun layoutKey(frame:UiSnapshot):String {
            if(previousFrame===frame)return previousLayout
            val shape=buildString {
                append(frame.activity);append('|');append(frame.widthPx);append('x');append(frame.heightPx)
                frame.elements.filter {!it.fromOcr}.map(::shape).sorted().forEach {append('|');append(it)}
            }
            previousFrame=frame;previousLayout=digest(shape)
            return previousLayout
        }
        private fun signature(frame:UiSnapshot,operation:String,target:UiElement):Entry? {
            if(frame.pkg!=pkg || frame.focusedInput?.isPassword==true || frame.imeVisible ||
                !target.enabled || !target.clickable || target.editable || target.checkable || target.fromOcr ||
                !target.bounds.isValid || target.resourceId.isBlank() || target !in frame.elements || frame.elements.size>512)return null
            val native=frame.elements.filter {!it.fromOcr}
            if(native.isEmpty())return null
            return Entry(appKey,version,layoutKey(frame),digest(operation),digest(shape(target)),0,0)
        }
        fun ticket(frame:UiSnapshot,operation:String,target:UiElement):Ticket?=signature(frame,operation,target)?.let(::Ticket)
        fun choose(frame:UiSnapshot,operation:String,candidates:List<UiElement>,nowMs:Long=System.currentTimeMillis()):UiElement? {
            val allowed=candidates.distinctBy {it.id}.mapNotNull {e->signature(frame,operation,e)?.let {e to it}}
            return memory.select(allowed,nowMs)
        }
        fun verified(ticket:Ticket?,nowMs:Long=System.currentTimeMillis()) {if(ticket!=null)memory.record(ticket,true,nowMs)}
        fun failed(ticket:Ticket?) {if(ticket!=null)memory.record(ticket,false,System.currentTimeMillis())}
    }
    @Synchronized private fun select(candidates:List<Pair<UiElement,Entry>>,now:Long):UiElement? {
        val matches=candidates.mapNotNull { (element,probe)->entries[key(probe)]?.let {element to it} }
            .filter {(_,e)->now>=e.verifiedAtMs && now-e.verifiedAtMs<=30L*DAY}
        // Conflicting successful entrances remain ambiguous, even when one has more observations.
        if(matches.size!=1)return null
        val (target,e)=matches.single()
        val decayed=e.successes-((now-e.verifiedAtMs)/(7L*DAY)).toInt()
        return target.takeIf {decayed>=3}
    }
    private fun record(ticket:Ticket,success:Boolean,now:Long) {
        if(!ticket.recorded.compareAndSet(false,true))return
        synchronized(this) {
            val e=ticket.entry;val k=key(e)
            // A confirmed newer app version invalidates its previous associations.
            if(success)entries.entries.removeAll {it.value.app==e.app && it.value.version!=e.version}
            if(!success)entries.remove(k)
            else {
                val old=entries[k]?.takeIf {now>=it.verifiedAtMs && now-it.verifiedAtMs<=30L*DAY}
                entries[k]=e.copy(successes=((old?.successes ?: 0)+1).coerceAtMost(64),verifiedAtMs=now)
            }
            while(entries.size>512)entries.remove(entries.minByOrNull {it.value.verifiedAtMs}!!.key)
        }
        changed()
    }
    companion object {
        private const val DAY=86400_000L
        fun operation(kind:String,target:String="")=kind+":"+digest(LocalActionRanker.normalize(target))
        private fun digest(value:String):String {
            val bytes=MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
            val hex="0123456789abcdef"
            return CharArray(bytes.size*2).also {out->bytes.forEachIndexed {i,b->
                val n=b.toInt() and 255;out[i*2]=hex[n ushr 4];out[i*2+1]=hex[n and 15]
            }}.concatToString()
        }
        private fun shape(e:UiElement)=listOf(e.resourceId,e.className,e.role,e.bounds.compactString(),
            e.clickable,e.longClickable,e.editable,e.checkable,e.selected,e.enabled).joinToString("/")
    }
}
