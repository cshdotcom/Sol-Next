// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.core.agent

/** Bounded to one execution and display. A changed video frame is not a new task result. */
internal class AppSwitchGuard {
    private var display:Int?=null
    private val path=ArrayDeque<String>()
    private val actions=ArrayDeque<Pair<Int,Int>>()
    private val receipts=mutableSetOf<Int>()

    fun reset() {
        path.clear()
        actions.clear()
    }

    fun observe(before:UiSnapshot?,after:UiSnapshot,progressedInsideApp:Boolean):Boolean {
        if(display!=after.displayId || before!=null && before.displayId!=after.displayId) {
            reset()
            display=after.displayId
        }
        val from=before?.takeIf { it.displayId==display }?.pkg.orEmpty().ifBlank {path.lastOrNull().orEmpty()}
        val to=after.pkg
        if(to.isBlank())return false
        if(from!=path.lastOrNull()) {
            reset()
            if(from.isNotBlank())path.addLast(from)
        }
        if(from==to) {
            if(progressedInsideApp) {
                path.clear()
                path.addLast(to)
            }
            return false
        }
        path.addLast(to)
        if(path.size>13)path.removeFirst()
        val end=path.lastIndex
        return (2..end/2).any { n -> (0..n).all { i -> path[end-i]==path[end-i-n] } }
    }

    // An evidence-backed observation can justify another visit. Rewording an old note cannot.
    fun receipt(text:String,frame:UiSnapshot?) {
        if(frame==null || text.length<5 || receipts.size>=128)return
        val label=frame.elements.firstOrNull { it.enabled && !it.editable && it.bounds.isValid &&
            it.label.length>=5 && it.label in text && !noise.containsMatchIn(it.resourceId) }?.label ?: return
        if(receipts.add(31*frame.pkg.hashCode()+stable(label).hashCode()))reset()
    }

    fun afterAction(before:UiSnapshot?,after:UiSnapshot,tool:String,key:String,ok:Boolean):String? {
        val navigation=tool=="app_open" || tool=="ui_navigate"
        val comparable=before!=null && before.displayId==after.displayId && before.pkg==after.pkg
        val track=comparable && !before.isGameOrCanvas && !after.isGameOrCanvas && tool in tracked &&
            before.elements.any { it.label.isNotBlank() }
        val previous=if(track)surface(checkNotNull(before)) else 0
        val next=if(track)surface(after) else 0
        val changed=comparable && ok && !navigation && (if(track) previous!=next ||
            before.imeVisible!=after.imeVisible || before.focusedInput!=after.focusedInput
            else meaningfulChange(before,after))
        if(observe(before,after,changed))return "检测到多个应用重复往返，未观察到任务进展。已停止切换，未核验完成。"
        if(!track) {
            actions.clear()
            return null
        }
        // Compare transitions including their targets. New list items, changed selections
        // and text input are different states even if the Android Activity is unchanged.
        val action=when(tool) {
            "app_open" -> if(key.contains("\"query\"")) key else tool
            else -> key
        }
        actions.addLast(previous to action.hashCode())
        if(actions.size>12)actions.removeFirst()
        val size=actions.size
        for(n in 1..size/2) {
            if(next!=actions[size-n].first || (0 until n).any { actions[size-n+it]!=actions[size-2*n+it] })continue
            if(n==1 && tool!="app_open" && tool!="ui_navigate")continue
            return "已停止重复操作。页面和操作路径连续两轮相同，没有新的核验结果。"
        }
        return null
    }

    companion object {
        private val tracked=setOf("app_open","ui_click","ui_navigate","ui_action_chain")
        private val noise=Regex("""(?:^|[/_])(?:clock|progress|countdown|elapsed_time|system_time|battery_level)(?:$|_)""",RegexOption.IGNORE_CASE)
        private val clock=Regex("""^\s*\d{1,2}[:：]\d{2}(?:[:：]\d{2})?(?:\s*[AP]M)?\s*$""",RegexOption.IGNORE_CASE)
        private fun stable(label:String)=if(label.length<=16 && clock.matches(label)) "" else label
        private fun surface(s:UiSnapshot):Int {
            var hash=s.activity.hashCode()*31+s.pkg.hashCode()
            for(e in s.elements) {
                if(!e.bounds.isValid || noise.containsMatchIn(e.resourceId))continue
                val label=stable(e.displayName)
                if(label.isBlank() && !e.isInteractive)continue
                hash=31*hash+label.hashCode()
                hash=31*hash+e.resourceId.hashCode()
                hash=31*hash+e.stateSignature().hashCode()
            }
            return hash
        }
        fun meaningfulChange(before:UiSnapshot,after:UiSnapshot):Boolean =
            before.displayId==after.displayId && (before.pkg!=after.pkg || before.activity!=after.activity ||
                before.imeVisible!=after.imeVisible || before.focusedInput!=after.focusedInput ||
                surface(before)!=surface(after))
    }
}
