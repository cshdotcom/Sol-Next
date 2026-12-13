package ai.sol.next.os

/** Candidates contain point membership in Android's touchable Region, never window frame bounds. */
internal object TouchOcclusion {
    data class Window(val id:Int,val layer:Int,val pkg:String,val application:Boolean,
                      val containsPoint:Boolean,val ownOverlay:Boolean=false,val title:String="")
    fun blocker(windows:List<Window>,targetPackage:String,targetWindow:Int?=null):Window? {
        val available=windows.filterNot {it.ownOverlay}
        val owner=targetWindow?.takeIf {it>=0}?.let {id->available.firstOrNull {it.id==id}}
            ?: available.filter {it.application && it.pkg==targetPackage}.maxByOrNull {it.layer}
        if(owner==null)return available.filter {it.containsPoint && !it.application && it.pkg!=targetPackage}.maxByOrNull {it.layer}
        return available.filter {it.containsPoint && it.id!=owner.id && it.layer>owner.layer}.maxByOrNull {it.layer}
    }
    fun acceptedReply(raw:String):Boolean {
        val text=raw.trim().replace(Regex("「[^」]*」|“[^”]*”"),"")
        if(text.isBlank() || listOf("执行失败","被取消","系统取消","未派发","未受理","未发出点击", "未找到", "未连接", "不可用", "已阻止", "已拦截", "目标被").any {it in text})return false
        return text.startsWith("已") || text.startsWith("✓") || text.startsWith("✔") ||
            text.startsWith("点击已受理") || text.startsWith("⚡") && ("已" in text || "直击" in text)
    }
}
