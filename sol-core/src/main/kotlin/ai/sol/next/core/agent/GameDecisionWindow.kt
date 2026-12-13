package ai.sol.next.core.agent

/** A visible deadline limits the lifetime of a decision, not the choice of game strategy. */
object GameDecisionWindow {
    data class Window(val frame:UiSnapshot,val seconds:Int,val observedAtMs:Long,val timerIds:Set<Int>,val state:Set<String>) {
        private val consumed=java.util.concurrent.atomic.AtomicBoolean()
        fun claim()=consumed.compareAndSet(false,true)
        fun remainingMs(nowMs:Long)=(seconds*1000L-(nowMs-observedAtMs).coerceAtLeast(0)-100L).coerceAtLeast(0)
        fun waitMs(requested:Long,nowMs:Long)=minOf(requested.coerceAtLeast(0),remainingMs(nowMs)/8,80L)
    }
    data class Target(val label:String,val resourceId:String,val bounds:UiBounds)
    data class Check(val allowed:Boolean,val reason:String,val element:UiElement?=null)
    private val idTimer=Regex("""(?:countdown|count_down|time_left|timeleft|remaining_time|remain_time|turn_timer|action_timer|decision_timer)""",RegexOption.IGNORE_CASE)
    private val explicit=Regex("""^(?:(?:剩余|剩下|倒计时|限时|操作时间|选择时间|本回合剩余)(?:时间)?\s*[:：]?\s*)(\d{1,2})\s*(?:秒|s)?$|^(?:time left|remaining|your turn)\s*[:：]?\s*(\d{1,2})\s*(?:s|sec|seconds)?$""",RegexOption.IGNORE_CASE)
    private val numeric=Regex("""^(\d{1,2})\s*(?:秒|s|sec|seconds)?$""",RegexOption.IGNORE_CASE)
    private val excluded=Regex("""广告|观看视频|视频奖励|充值|支付|重新连接|连接中|验证码|advertisement|watch ad|purchase|reconnect|captcha""",RegexOption.IGNORE_CASE)
    private fun visible(s:UiSnapshot)=s.elements.filter {it.enabled && it.bounds.isValid && !it.editable}
    private fun seconds(e:UiElement):Int? {
        val text=e.label.trim()
        val m=explicit.matchEntire(text)
        val n=m?.groupValues?.drop(1)?.firstOrNull {it.isNotBlank()}?.toIntOrNull()
            ?: if(idTimer.containsMatchIn(e.resourceId))numeric.matchEntire(text)?.groupValues?.get(1)?.toIntOrNull() else null
        return n?.takeIf {it in 1..15}
    }
    fun observe(frame:UiSnapshot?,nowMs:Long,game:Boolean):Window? {
        if(frame==null || !game || frame.pkg.isBlank() || frame.imeVisible)return null
        val nodes=visible(frame)
        if(nodes.any {it.role.contains("dialog",true) || excluded.containsMatchIn(it.label)})return null
        val timers=nodes.mapNotNull {e->seconds(e)?.let {e to it}}
        // Several simultaneous timers can belong to different players or phases.
        if(timers.size!=1)return null
        val ids=timers.map {it.first.id}.toSet()
        val stable=nodes.filter {it.id !in ids && it.label.isNotBlank()}.map {
            it.resourceId+"|"+it.label.trim()+"|"+it.bounds.compactString()
        }.toSet()
        if(stable.isEmpty())return null
        return Window(frame,timers.single().second,nowMs,ids,stable)
    }
    fun target(window:Window,id:Int?=null,text:String?=null,x:Int?=null,y:Int?=null):Target? {
        val nodes=visible(window.frame).filter {it.id !in window.timerIds && it.label.isNotBlank()}
        val matches=when {
            id!=null -> nodes.filter {it.id==id}
            !text.isNullOrBlank() -> nodes.filter {it.label.trim()==text.trim()}
            x!=null && y!=null -> nodes.filter {x in it.bounds.left..it.bounds.right && y in it.bounds.top..it.bounds.bottom}
            else -> emptyList()
        }
        val e=matches.singleOrNull() ?: return null
        return Target(e.label.trim(),e.resourceId,e.bounds)
    }
    fun check(window:Window,after:UiSnapshot?,target:Target?,nowMs:Long):Check {
        if(nowMs<window.observedAtMs || window.remainingMs(nowMs)<=0)return Check(false,"决策窗口已过期，重新观察当前回合。")
        if(after==null || after.pkg!=window.frame.pkg || after.displayId!=window.frame.displayId ||
            after.activity!=window.frame.activity || after.widthPx!=window.frame.widthPx || after.heightPx!=window.frame.heightPx)
            return Check(false,"游戏画面或屏幕已变化。")
        val fresh=observe(after,nowMs,true) ?: return Check(false,"原倒计时窗口已消失或被遮挡。")
        if(fresh.seconds>window.seconds)return Check(false,"倒计时重新开始，旧回合决策失效。")
        if(fresh.state!=window.state)return Check(false,"游戏状态已更新，需要按新画面作决定。")
        if(target==null)return Check(false,"限时操作缺少可复核的目标，先定位当前控件。")
        val matched=visible(after).filter {it.id !in fresh.timerIds && it.label.trim()==target.label &&
            it.resourceId==target.resourceId && it.bounds==target.bounds}.singleOrNull()
            ?: return Check(false,"原目标已移动、消失或不唯一。")
        return Check(true,"当前窗口和目标已核验。",matched)
    }
}
