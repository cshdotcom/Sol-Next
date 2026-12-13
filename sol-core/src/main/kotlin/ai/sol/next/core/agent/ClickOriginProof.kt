package ai.sol.next.core.agent

import ai.sol.next.core.graph.OsDriverPort
import ai.sol.next.core.graph.SolTaskRun
import kotlinx.coroutines.currentCoroutineContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.withContext

/** Scope a single dispatch to the observation used to select it. Only the chosen target is retained for this coroutine. */
class ClickOriginProof private constructor(
    private val sequence:Long, private val display:Int, private val app:String, private val activity:String,
    private val width:Int,private val height:Int,private val element:UiElement?,
):AbstractCoroutineContextElement(Key) {
    companion object Key:CoroutineContext.Key<ClickOriginProof> {
        fun from(s:UiSnapshot,id:Int?)=ClickOriginProof(s.snapshotId,s.displayId,s.pkg,s.activity,s.widthPx,s.heightPx,
            if(id==null)null else s.elements.singleOrNull{it.id==id})
    }

    fun matches(snapshotId:Long,displayId:Int,pkg:String,screen:String,w:Int,h:Int,id:Int?,live:UiElement?):Boolean =
        sequence==snapshotId && display==displayId && app==pkg && activity==screen && width==w && height==h &&
            (id==null || element!=null && element.id==id && element==live)
}

internal suspend fun OsDriverPort.clickObserved(
    snapshot:UiSnapshot?,id:Int?=null,text:String?=null,xNorm:Int?=null,yNorm:Int?=null,
    longPress:Boolean=false,longPressDurationMs:Long=750L
):GroundedActionResult {
    if(snapshot==null)return GroundedActionResult(false,"缺少当前画面，未发送点击",method="no_observation")
    val observed=id?.let(snapshot::elementById)
    val anchor=if(longPress || observed==null)observed else ControlAnchor.resolve(snapshot,observed)
    val chosen=anchor?.id ?: id
    val guard=currentCoroutineContext()[SolTaskRun]?.pendingTap
    if(guard?.pending(snapshot,chosen,text,xNorm,yNorm,System.nanoTime()/1_000_000L)==true) {
        awaitForegroundChange(90L)
        refreshObservedPage(snapshot)
        return GroundedActionResult(false,"上一次点击仍待核验。请读取当前结果、检查遮挡或可见输入状态，未重复点击。",
            method="pending_receipt_blocked")
    }
    val result=withContext(ClickOriginProof.from(snapshot,chosen)){
        groundedClick(chosen,text,xNorm,yNorm,longPress,longPressDurationMs)
    }
    guard?.received(snapshot,chosen,text,xNorm,yNorm,System.nanoTime()/1_000_000L,result)
    return result
}
