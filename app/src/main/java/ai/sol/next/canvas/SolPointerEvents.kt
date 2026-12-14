package ai.sol.next.canvas

import ai.sol.next.core.graph.MultiTouchTrack
import android.os.SystemClock
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/** Visual telemetry only. No replay into a new window, no capture and no suspension on an input thread. */
internal object SolPointerEvents {
    data class Gesture(val displayId:Int,val startMs:Long,val tracks:List<MultiTouchTrack>)
    private val bus=MutableSharedFlow<Gesture>(replay=0,extraBufferCapacity=48,onBufferOverflow=BufferOverflow.DROP_OLDEST)
    val events:SharedFlow<Gesture> = bus.asSharedFlow()
    val visible:Boolean get()=bus.subscriptionCount.value>0
    fun show(displayId:Int,tracks:List<MultiTouchTrack>) {
        if(!visible || displayId<0 || tracks.size>5)return
        bus.tryEmit(Gesture(displayId,SystemClock.uptimeMillis(),tracks.toList()))
    }
    fun clear(displayId:Int){if(visible)show(displayId,emptyList())}
    fun tap(displayId:Int,xNorm:Int,yNorm:Int,holdMs:Long=55L) {
        if(visible)show(displayId,listOf(MultiTouchTrack(xNorm,yNorm,xNorm,yNorm,0L,holdMs.coerceAtLeast(1))))
    }
    fun swipe(displayId:Int,x1:Int,y1:Int,x2:Int,y2:Int,durationMs:Long) {
        if(visible)show(displayId,listOf(MultiTouchTrack(x1,y1,x2,y2,0L,durationMs.coerceAtLeast(1))))
    }
}
