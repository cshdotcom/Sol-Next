package ai.sol.next.assist

import java.time.Instant
import java.time.ZoneId

/** Workspace-local facts, ordered by the next decision that actually needs attention. */
internal data class BriefLine(
    val source:String,val text:String,val at:Long=0,
    val urgent:Boolean=false,val verify:Boolean=false,val active:Boolean=false,val allDay:Boolean=false
)
internal object BriefAgenda {
    fun rank(items:List<BriefLine>,now:Long,zone:ZoneId):List<BriefLine> {
        val tomorrow=Instant.ofEpochMilli(now).atZone(zone).toLocalDate().plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        fun bucket(v:BriefLine)=when {
            v.verify->0
            v.urgent->1
            v.active->2
            v.at in now..(now+3600000L)->3
            v.at in now until tomorrow->4
            v.at>0->5
            else->6
        }
        return items.asSequence().filter {it.text.isNotBlank()}.distinct()
            .sortedWith(compareBy<BriefLine> {bucket(it)}.thenBy {if(it.at>0)it.at else Long.MAX_VALUE})
            .take(50).toList()
    }
    fun suggestion(items:List<BriefLine>,hour:Int)=when {
        items.any{it.verify}->items.first {it.verify}.source
        items.any{it.urgent}->items.first {it.urgent}.source
        items.any{it.active}->items.first {it.active}.source
        items.isNotEmpty()->items.first().source
        hour in 5..10->"memory"
        hour in 11..17->"write"
        else->"notes"
    }
}
