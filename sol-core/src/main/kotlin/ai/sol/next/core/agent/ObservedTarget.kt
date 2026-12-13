package ai.sol.next.core.agent

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Keys describe an input target, never the model's explanation for clicking it. */
internal object ObservedTarget {
    private fun JsonObject.field(name:String)=(get(name) as? JsonPrimitive)?.content.orEmpty().trim()
    fun navigation(action:String)=action.lowercase() in setOf("back","返回","go_back","navigate_back")
    fun freeNavigation(tool:String,args:JsonObject)=tool=="ui_scroll" ||
        tool=="ui_navigate" && !navigation(args.field("action").ifBlank{"back"})
    fun stopOnNoChange(tool:String,repeat:Int,unchanged:Int)=tool=="ui_click" || tool=="ui_navigate" ||
        repeat>=2 || unchanged>=2
    fun key(tool:String,args:JsonObject,s:UiSnapshot?):String {
        if(tool=="ui_navigate")return tool+":"+args.field("action").ifBlank{"back"}.lowercase()
        if(tool!="ui_click" || s==null || s.isGameOrCanvas)return "$tool:$args"
        val id=args.field("id").removePrefix("#").toIntOrNull()
        val text=args.field("text")
        val el=if(id!=null)s.elements.firstOrNull{it.id==id}
            else s.elements.singleOrNull{it.enabled && it.displayName==text && text.isNotBlank()}
        val key=when {
            el!=null -> listOf(el.resourceId,el.displayName,el.role,el.bounds.compactString(),el.checked,el.selected).joinToString("|")
            text.isNotBlank() -> "$text|"+args.field("near_text")
            else -> args.field("x")+","+args.field("y")
        }
        return "$tool:$key"
    }
    fun stillSame(before:UiSnapshot,after:UiSnapshot?):Boolean {
        if(after==null || before.displayId!=after.displayId || before.mode!=after.mode ||
            before.pkg.isBlank() || before.pkg!=after.pkg || before.widthPx!=after.widthPx || before.heightPx!=after.heightPx ||
            before.activity!=after.activity || before.imeVisible!=after.imeVisible)return false
        return if(before.structuralHash.isNotEmpty())before.structuralHash==after.structuralHash
            else before.elements.map { it.fingerprintKey() }==after.elements.map { it.fingerprintKey() }
    }
}
