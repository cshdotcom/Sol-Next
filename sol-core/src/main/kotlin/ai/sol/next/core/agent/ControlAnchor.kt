package ai.sol.next.core.agent

/** Bind text pixels to the unique native action they describe. No nearest-neighbour guesses. */
internal object ControlAnchor {
    private fun controls(frame:UiSnapshot) = frame.elements.asSequence().filter {
        it.enabled && !it.fromOcr && it.id>0 && it.bounds.isValid && !it.editable && !it.checkable &&
            it.clickable && !it.scrollable && it.bounds.area<140000
    }
    private fun contains(outer:UiBounds,inner:UiBounds) =
        inner.centerX in outer.left..outer.right && inner.centerY in outer.top..outer.bottom &&
            (minOf(outer.right,inner.right)-maxOf(outer.left,inner.left)).coerceAtLeast(0).toLong()*
            (minOf(outer.bottom,inner.bottom)-maxOf(outer.top,inner.top)).coerceAtLeast(0)*10>=inner.area.toLong()*9
    fun resolve(frame:UiSnapshot,node:UiElement):UiElement {
        if(!node.fromOcr || node.label.isBlank() || !node.bounds.isValid || frame.isGameOrCanvas ||
            !node.enabled || frame.imeVisible || frame.focusedInput?.isPassword==true)return node
        val options=controls(frame).filter { contains(it.bounds,node.bounds) }.toList()
        val target=options.singleOrNull() ?: return node
        val label=target.label.ifBlank{target.hint}.trim()
        if(!label.equals(node.label.trim(),true))return node
        return target
    }
}

/** A content animation or an OCR/native id change isn't a receipt for an earlier tap. */
internal class PendingTap {
    private data class Anchor(val display:Int,val pkg:String,val activity:String,val width:Int,val height:Int,
                              val x:Int,val y:Int,val label:String,val checked:Boolean?,val selected:Boolean?)
    private var last:Anchor?=null
    private var at=0L
    private fun target(f:UiSnapshot,id:Int?,text:String?,x:Int?,y:Int?):Anchor? {
        if(f.isGameOrCanvas || f.pkg.isBlank())return null
        val item=id?.let(f::elementById) ?: if(text.isNullOrBlank())null else
            f.elements.singleOrNull{it.enabled && it.label==text}
        return Anchor(f.displayId,f.pkg,f.activity,f.widthPx,f.heightPx,item?.bounds?.centerX ?: x ?: return null,
            item?.bounds?.centerY ?: y ?: return null,item?.label?.trim().orEmpty(),item?.checked,item?.selected)
    }
    @Synchronized fun pending(f:UiSnapshot,id:Int?,text:String?,x:Int?,y:Int?,now:Long):Boolean {
        val old=last ?: return false
        if(now-at !in 0L..2200L){last=null;return false}
        val n=target(f,id,text,x,y) ?: return false
        return n.display==old.display && n.pkg==old.pkg && n.activity==old.activity &&
            n.width==old.width && n.height==old.height &&
            kotlin.math.abs(n.x-old.x)<=12 && kotlin.math.abs(n.y-old.y)<=12 &&
            (old.label.isEmpty() || n.label.isEmpty() || n.label==old.label) &&
            (n.checked==null || old.checked==null || n.checked==old.checked && n.selected==old.selected)
    }
    @Synchronized fun received(f:UiSnapshot,id:Int?,text:String?,x:Int?,y:Int?,now:Long,result:GroundedActionResult) {
        if(result.method=="accepted_pending_verification") {
            last=target(f,id,text,x,y);at=now
        } else if(result.ok)last=null
    }
}
