package ai.sol.next.os

import ai.sol.next.bg.SolVirtualDisplay
import ai.sol.next.core.agent.MotionFit
import ai.sol.next.core.graph.MultiTouchPoint
import ai.sol.next.core.graph.MultiTouchTrack
import android.app.Presentation
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.os.SystemClock
import android.view.Display
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

// The display's own timeout is a recoverable measurement failure. Parent cancellation
// still propagates when the user closes the panel or changes accounts.
internal suspend fun awaitProbeSurface(ready:Deferred<Unit>,timeoutMs:Long=2000L) {
    check(withTimeoutOrNull(timeoutMs){ ready.await();true }==true) { "Calibration surface unavailable" }
}

/** Receives input only in a Sol-owned, otherwise idle virtual display supplied by the caller.
 * No app is launched, no main-display touch is injected, and closing never destroys the display. */
class VirtualTouchProbe private constructor(
    private val outer:Context,private val vd:SolVirtualDisplay,private val display:Display,
    val width:Int,val height:Int,val rotation:Int,private val lease:Any,
) {
    data class Case(val id:String,val tracks:List<MultiTouchTrack>)
    @kotlinx.serialization.Serializable data class Pointer(val id:Int,val rawX:Float,val rawY:Float)
    @kotlinx.serialization.Serializable data class Event(val displayId:Int,val action:Int,val actionIndex:Int,val eventTimeMs:Long,
                     val downTimeMs:Long,val receivedAtMs:Long,val pointers:List<Pointer>,val historical:Boolean)
    @kotlinx.serialization.Serializable data class Trace(val trial:MotionFit.Trial,val events:List<Event>,val injectionAccepted:Boolean,
                     val complete:Boolean,val reason:String,val startedAtMs:Long,
                     val width:Int,val height:Int,val rotation:Int)
    val displayId:Int get()=display.displayId
    private val closed=AtomicBoolean(false)
    private val closeFinished=CompletableDeferred<Unit>()
    private val lock=Mutex()
    private val active=AtomicReference<Receiver?>(null)
    private val ready=CompletableDeferred<Unit>()
    private lateinit var pad:ProbeView
    private lateinit var presentation:Presentation
    @Volatile var lastTrace:Trace?=null
        private set

    private fun owns()=!closed.get() && leases[displayId]===lease && display.isValid &&
        vd.aliveCached && vd.displayId==displayId && !vd.isSecureProtected && display.rotation==rotation &&
        vd.cachedTopPackage().let {it.isBlank() || it==outer.packageName}
    private fun surfaceReady():Boolean {
        if(!owns() || !::pad.isInitialized || !::presentation.isInitialized || !presentation.isShowing ||
            !pad.isAttachedToWindow || pad.display?.displayId!=displayId || pad.width!=width || pad.height!=height)return false
        val location=IntArray(2);pad.getLocationOnScreen(location)
        return location[0]==0 && location[1]==0
    }
    private fun show() {
        presentation=object:Presentation(outer,display,android.R.style.Theme_Material_Light_NoActionBar_Fullscreen) {
            override fun onCreate(savedInstanceState:Bundle?) {
                super.onCreate(savedInstanceState)
                window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                window?.setLayout(WindowManager.LayoutParams.MATCH_PARENT,WindowManager.LayoutParams.MATCH_PARENT)
                pad=ProbeView(context)
                setContentView(pad)
            }
            override fun onStop() {
                active.get()?.abort("靶场窗口已关闭")
                super.onStop()
            }
        }
        presentation.show()
        presentation.window?.setLayout(WindowManager.LayoutParams.MATCH_PARENT,WindowManager.LayoutParams.MATCH_PARENT)
    }

    /** Returns the actually received UP coordinate. A native dispatch receipt alone is insufficient. */
    suspend fun tap(xPx:Int,yPx:Int):Pair<Float,Float> {
        require(xPx in 0 until width && yPx in 0 until height)
        val expected=listOf(MotionFit.Point(0,0,xPx.toFloat(),yPx.toFloat(),"DOWN"),
            MotionFit.Point(0,28,xPx.toFloat(),yPx.toFloat(),"UP"))
        val result=measure(expected,1,28,listOf(listOf(xPx.toFloat() to yPx.toFloat()))) {vd.injectTapPx(xPx,yPx)}
        check(result.complete){result.reason}
        val up=result.trial.received.last {it.id==0 && it.action=="UP"}
        return up.x to up.y
    }

    /** Expected points always come from the uncorrected targets, even if vd has a candidate map. */
    suspend fun trace(tracks:List<MultiTouchTrack>):Trace {
        val frozen=VirtualProbePlans.freeze(tracks)
        val expected=VirtualProbePlans.expected(frozen,width,height)
        val drawn=frozen.map {t->t.timedPoints().map {p->p.x*(width-1)/999f to p.y*(height-1)/999f}}
        return measure(expected,frozen.size,frozen.maxOf {it.endMs},drawn) {vd.injectTimedMultiTouchNorm(frozen)}
    }
    fun standardCases():List<Case> = VirtualProbePlans.standardCases()

    private suspend fun measure(expected:List<MotionFit.Point>,fingers:Int,duration:Long,
                                drawn:List<List<Pair<Float,Float>>>,inject:()->Boolean):Trace=lock.withLock {
        currentCoroutineContext().ensureActive()
        check(owns()){"靶场虚拟屏已变化，未发送触控"}
        val receiver=withContext(Dispatchers.Main.immediate) {
            check(surfaceReady()){"靶场尚未完整显示，未发送触控"}
            Receiver(SystemClock.uptimeMillis(),fingers).also {r->active.set(r);pad.paths=drawn;pad.invalidate()}
        }
        var accepted=false
        var reason=""
        try {
            val finished=withTimeoutOrNull(duration+1800L) {
                coroutineScope {
                    // Keep cancellation independent from the blocking Binder dispatch. Releasing this
                    // reserved display interrupts the timed shell owner before this scope can return.
                    val sending=async(Dispatchers.IO) { if(owns())inject() else false }
                    try {
                        accepted=sending.await()
                        if(!accepted){receiver.abort("系统未确认触控派发");return@coroutineScope false}
                        receiver.ended.await()
                    } finally {
                        if(!currentCoroutineContext().isActive)withContext(NonCancellable+Dispatchers.IO) {
                            if(leases[displayId]===lease)vd.releaseTouchFrame()
                        }
                    }
                }
            }
            if(finished!=true)reason=receiver.problem().ifBlank {"未收到完整触控序列"}
            if(!withContext(Dispatchers.Main.immediate){surfaceReady()})reason="测量期间屏幕或靶场位置发生变化"
        } catch(c:CancellationException) {
            receiver.abort("本次测量已取消")
            withContext(NonCancellable+Dispatchers.IO){if(leases[displayId]===lease)vd.releaseTouchFrame()}
            throw c
        } catch(e:Exception) {
            reason=e.message ?: "测量未完成"
            receiver.abort(reason)
        } finally {
            active.compareAndSet(receiver,null)
            if(!accepted || reason.isNotEmpty())withContext(NonCancellable+Dispatchers.IO) {
                if(leases[displayId]===lease)vd.releaseTouchFrame()
            }
        }
        val eventCopy=receiver.events()
        val observations=VirtualProbePlans.observed(eventCopy,receiver.origin)
        val complete=accepted && reason.isEmpty() && receiver.complete()
        Trace(MotionFit.Trial(expected,observations,displayId),eventCopy,accepted,complete,
            if(complete)"靶场已收到全部手指的DOWN和UP，轨迹精度由MotionFit核验" else reason.ifBlank {receiver.problem().ifBlank {"靶场回执不完整"}},
            receiver.origin,width,height,rotation).also {lastTrace=it}
    }

    /** Waits for release and dismissal before giving the reserved display back to its owner. */
    suspend fun close() {
        if(!closed.compareAndSet(false,true)) {
            withContext(NonCancellable){closeFinished.await()}
            return
        }
        withContext(NonCancellable) {
            active.getAndSet(null)?.abort("靶场已关闭")
            try {
                withContext(Dispatchers.IO){if(leases[displayId]===lease)vd.releaseTouchFrame()}
                // A release request cancels the shell owner; the measurement lock also waits
                // for its original Binder call to finish before this display can be reused.
                lock.withLock { }
            } finally {
                try {withContext(Dispatchers.Main.immediate){if(::presentation.isInitialized)presentation.dismiss()}}
                finally {leases.remove(displayId,lease);closeFinished.complete(Unit)}
            }
        }
    }

    private inner class Receiver(val origin:Long,private val fingerCount:Int) {
        val ended=CompletableDeferred<Boolean>()
        private val data=ArrayList<Event>(128)
        private val down=HashSet<Int>()
        private val held=HashSet<Int>()
        private val up=HashSet<Int>()
        private var error=""
        @Synchronized fun abort(message:String){if(error.isEmpty())error=message;ended.complete(false)}
        @Synchronized fun events():List<Event> = data.toList()
        @Synchronized fun problem():String=error
        @Synchronized fun complete()=error.isEmpty() && down.size==fingerCount && up==down && held.isEmpty()
        @Synchronized fun record(event:Event) {
            if(ended.isCompleted)return
            if(event.displayId!=displayId){data+=event;abort("事件送达了不同的显示屏");return}
            if(data.size>=8192){abort("接收轨迹超过本次测量容量");return}
            if(event.eventTimeMs<origin){abort("收到早于本次派发的触控，取消本次测量");return}
            data+=event
            if(event.historical)return
            val id=event.pointers.getOrNull(event.actionIndex)?.id
            when(event.action) {
                MotionEvent.ACTION_DOWN,MotionEvent.ACTION_POINTER_DOWN->{
                    if(id==null || !down.add(id) || !held.add(id))abort("重复或缺失的触点按下")
                }
                MotionEvent.ACTION_UP,MotionEvent.ACTION_POINTER_UP->{
                    if(id==null || !held.remove(id) || !up.add(id))abort("未对应到按下的抬起")
                    else if(complete())ended.complete(true)
                }
                MotionEvent.ACTION_CANCEL->abort("系统取消了触控")
            }
            if(down.size>fingerCount || event.pointers.any {it.id !in down})abort("收到额外或未知的手指")
        }
    }

    private inner class ProbeView(context:Context):View(context) {
        var paths:List<List<Pair<Float,Float>>> = emptyList()
        private val paint=Paint(Paint.ANTI_ALIAS_FLAG)
        init {isClickable=true;isFocusable=true;setBackgroundColor(Color.WHITE)}
        override fun onSizeChanged(w:Int,h:Int,oldw:Int,oldh:Int) {
            super.onSizeChanged(w,h,oldw,oldh)
            post {if(surfaceReady())ready.complete(Unit)}
        }
        override fun onDraw(canvas:Canvas) {
            canvas.drawColor(Color.WHITE)
            paint.color=Color.rgb(42,49,60);paint.style=Paint.Style.FILL;paint.textSize=24f
            canvas.drawText("SOL · controlled virtual touch probe · display $displayId",24f,40f,paint)
            paint.color=Color.rgb(60,110,190);paint.strokeWidth=2f
            for(path in paths) {
                for(i in 1 until path.size)canvas.drawLine(path[i-1].first,path[i-1].second,path[i].first,path[i].second,paint)
                for(point in path)canvas.drawCircle(point.first,point.second,6f,paint)
            }
        }
        override fun onTouchEvent(event:MotionEvent):Boolean {
            val receiver=active.get() ?: return true
            val received=SystemClock.uptimeMillis()
            // InputEvent.getDisplayId is hidden from the public SDK. The receiving View
            // provides the actual destination display, independently of the requested one.
            val receivedDisplayId=this.display?.displayId ?: -1
            if(event.actionMasked==MotionEvent.ACTION_MOVE)for(h in 0 until event.historySize) {
                receiver.record(Event(receivedDisplayId,MotionEvent.ACTION_MOVE,0,event.getHistoricalEventTime(h),event.downTime,received,
                    List(event.pointerCount){p->Pointer(event.getPointerId(p),
                        event.getHistoricalX(p,h)+event.getRawX(p)-event.getX(p),
                        event.getHistoricalY(p,h)+event.getRawY(p)-event.getY(p))},true))
            }
            receiver.record(Event(receivedDisplayId,event.actionMasked,event.actionIndex,event.eventTime,event.downTime,received,
                List(event.pointerCount){p->Pointer(event.getPointerId(p),event.getRawX(p),event.getRawY(p))},false))
            return true
        }
    }

    companion object {
        private val leases=ConcurrentHashMap<Int,Any>()
        suspend fun open(context:Context,vd:SolVirtualDisplay):VirtualTouchProbe {
            require(vd.measurementOnly && vd.displayId>Display.DEFAULT_DISPLAY){"靶场只接受新空闲虚拟屏"}
            val manager=context.getSystemService(DisplayManager::class.java)
            val display=checkNotNull(manager?.getDisplay(vd.displayId)){"虚拟屏不存在"}
            val top=withContext(Dispatchers.IO){check(vd.isAlive(true));vd.topPackage()}
            require(top.isBlank() || top==context.packageName){"该虚拟屏正在运行其他应用"}
            val size=Point()
            @Suppress("DEPRECATION")
            display.getRealSize(size)
            require(size.x>=2 && size.y>=2 && !vd.isSecureProtected)
            val lease=Any()
            check(leases.putIfAbsent(vd.displayId,lease)==null){"该虚拟屏已有测量"}
            val probe=VirtualTouchProbe(context,vd,display,size.x,size.y,display.rotation,lease)
            try {
                withContext(Dispatchers.Main.immediate){probe.show()}
                awaitProbeSurface(probe.ready)
                return probe
            } catch(e:Throwable){probe.close();throw e}
        }
    }
}

/** Pure plan/event conversion shared by tests. No fitted coordinates are substituted here. */
internal object VirtualProbePlans {
    fun freeze(tracks:List<MultiTouchTrack>):List<MultiTouchTrack> {
        require(tracks.size in 1..5)
        return tracks.map {t->
            require(t.startMs>=0 && t.endMs>t.startMs && t.endMs<=12000 && t.points.size<=1022)
            val copy=t.copy(points=t.points.toList());val points=copy.timedPoints()
            require(points.all {it.x in 0..999 && it.y in 0..999} && points.zipWithNext().all {(a,b)->a.atMs<b.atMs})
            require(copy.points.isEmpty() || copy.points==points || copy.points==points.subList(1,points.lastIndex))
            copy
        }
    }
    fun expected(tracks:List<MultiTouchTrack>,width:Int,height:Int):List<MotionFit.Point> {
        require(width>=2 && height>=2)
        val out=ArrayList<MotionFit.Point>()
        tracks.forEachIndexed {id,t->
            val times=sortedSetOf(t.startMs,t.endMs)
            t.timedPoints().forEach {times+=it.atMs}
            var at=t.startMs+8L;while(at<t.endMs){times+=at;at+=8L}
            for(time in times) {
                val p=t.sampleAt(time)
                out+=MotionFit.Point(id,time,p.first*(width-1)/999f,p.second*(height-1)/999f,
                    if(time==t.startMs)"DOWN" else if(time==t.endMs)"UP" else "MOVE")
            }
        }
        return out.sortedWith(compareBy({it.atMs},{it.id}))
    }
    fun observed(events:List<VirtualTouchProbe.Event>,origin:Long):List<MotionFit.Point> = buildList {
        for(event in events)for((index,p) in event.pointers.withIndex()) {
            val action=when {
                event.historical->"MOVE"
                event.action==MotionEvent.ACTION_CANCEL->"CANCEL"
                event.action==MotionEvent.ACTION_DOWN || event.action==MotionEvent.ACTION_POINTER_DOWN->if(index==event.actionIndex)"DOWN" else "MOVE"
                event.action==MotionEvent.ACTION_UP || event.action==MotionEvent.ACTION_POINTER_UP->if(index==event.actionIndex)"UP" else "MOVE"
                else->"MOVE"
            }
            add(MotionFit.Point(p.id,event.eventTimeMs-origin,p.rawX,p.rawY,action,event.receivedAtMs-origin))
        }
    }
    fun standardCases():List<VirtualTouchProbe.Case> {
        fun p(x:Int,y:Int,t:Long)=MultiTouchPoint(x,y,t)
        fun t(x:Int,y:Int,ex:Int,ey:Int,start:Long=0,end:Long=280,points:List<MultiTouchPoint> = emptyList())=
            MultiTouchTrack(x,y,ex,ey,start,end,points)
        fun c(id:String,vararg tracks:MultiTouchTrack)=VirtualTouchProbe.Case(id,tracks.toList())
        return listOf(
            c("single-horizontal-upper",t(140,210,850,210,end=240)),
            c("single-vertical-left",t(210,180,210,820,end=260)),
            c("single-hold-diagonal",t(170,680,760,390,end=520,points=listOf(p(170,680,260)))),
            c("single-corner-left",t(250,240,780,740,end=450,points=listOf(p(250,740,260)))),
            c("single-horizontal-lower",t(850,760,180,760,end=230)),
            c("single-vertical-right",t(780,820,780,160,end=270)),
            c("single-diagonal-down",t(170,190,840,810,end=300)),
            c("single-hold-corner",t(760,210,240,700,end=580,points=listOf(p(760,210,180),p(760,700,380)))),
            c("ab-single-three-turns",t(340,300,680,420,end=420,points=listOf(p(340,650,140),p(680,650,280)))),
            c("ab-single-hold",t(300,570,720,290,end=500,points=listOf(p(300,570,240)))),
            c("multi-pinch-out",t(380,500,200,500),t(620,500,800,500)),
            c("multi-pinch-in",t(300,300,450,300,end=260),t(700,300,550,300,end=260)),
            c("multi-rotate",t(300,300,700,700,end=360,points=listOf(p(300,700,180))),t(700,700,300,300,end=360,points=listOf(p(700,300,180)))),
            VirtualTouchProbe.Case("multi-five-vertical",(0..4).map {i->t(140+i*170,220,140+i*170,780,end=300)}),
            VirtualTouchProbe.Case("multi-five-staggered",(0..4).map {i->t(150+i*170,750,150+i*170,350,i*40L,i*40L+260)}),
            c("multi-two-hold",t(250,500,750,500,end=500,points=listOf(p(250,500,250))),t(750,650,250,650,end=500,points=listOf(p(750,650,250)))),
            VirtualTouchProbe.Case("multi-five-diagonal",(0..4).map {i->t(160+i*150,180+i*90,220+i*150,480+i*80,i*12L,i*12L+320)}),
            VirtualTouchProbe.Case("multi-five-hold",(0..4).map {i->t(140+i*170,400+i*40,140+i*170,400+i*40,i*30L,i*30L+300)}),
            c("ab-multi-rotate",t(350,260,650,740,end=360,points=listOf(p(260,650,170))),t(650,740,350,260,end=360,points=listOf(p(740,350,170)))),
            VirtualTouchProbe.Case("ab-multi-five-hold-staggered",(0..4).map {i->t(180+i*150,680,170+i*150,260,i*25L,i*25L+360,points=listOf(p(180+i*150,680,i*25L+100),p(175+i*150,470,i*25L+220)))})
        )
    }
}
