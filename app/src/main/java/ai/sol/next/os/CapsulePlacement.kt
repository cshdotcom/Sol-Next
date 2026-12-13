package ai.sol.next.os

import kotlin.math.abs

/** Discrete corner placement. No pointer following, and recent manual placement wins. */
internal object CapsulePlacement {
    data class Box(val left:Int,val top:Int,val right:Int,val bottom:Int) {
        val width get()=(right-left).coerceAtLeast(0)
        val height get()=(bottom-top).coerceAtLeast(0)
        fun overlap(other:Box):Long=(minOf(right,other.right)-maxOf(left,other.left)).coerceAtLeast(0).toLong()*
            (minOf(bottom,other.bottom)-maxOf(top,other.top)).coerceAtLeast(0)
    }
    fun choose(safe:Box,current:Box,obstacles:List<Box>,now:Long,manualUntil:Long,lastMove:Long,display:Int=0):Box {
        if(display!=0 || safe.width<current.width || safe.height<current.height || current.width==0 || current.height==0)return current
        fun at(x:Int,y:Int)=Box(x,y,x+current.width,y+current.height)
        val clamped=at(current.left.coerceIn(safe.left,safe.right-current.width),current.top.coerceIn(safe.top,safe.bottom-current.height))
        if(clamped!=current)return clamped
        if(now<manualUntil || now-lastMove<2500)return current
        fun cost(box:Box)=obstacles.sumOf{box.overlap(it)}
        val before=cost(current);if(before==0L)return current
        val candidates=listOf(at(safe.left,safe.top),at(safe.right-current.width,safe.top),
            at(safe.left,safe.bottom-current.height),at(safe.right-current.width,safe.bottom-current.height))
        val best=candidates.minWith(compareBy<Box>{cost(it)}.thenBy{abs(it.left-current.left)+abs(it.top-current.top)})
        return if(cost(best)+current.width.toLong()*current.height/8<before)best else current
    }
    fun status(state:String,lang:String)=when(state) {
        "done" -> listOf("已核验","Verified","Проверено")
        "running" -> listOf("执行中","Running","Выполняется")
        "human_takeover" -> listOf("本屏已暂停","Screen paused","Экран приостановлен")
        "waiting_input","waiting_user" -> listOf("等待答复","Waiting for reply","Ожидается ответ")
        "queued","pending" -> listOf("排队中","Queued","В очереди")
        "cancelled" -> listOf("已取消","Cancelled","Отменено")
        "error","incomplete" -> listOf("未完成，待处理","Incomplete","Не завершено")
        else -> listOf("待命","Standby","Ожидание")
    }[when(lang.substringBefore('-')){"en"->1;"ru"->2;else->0}]
}
