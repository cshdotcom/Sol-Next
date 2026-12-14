package ai.sol.next.os

import ai.sol.next.BuildConfig
import ai.sol.next.SolNextApp
import ai.sol.next.bg.SolVirtualDisplay
import ai.sol.next.core.agent.MotionFit
import ai.sol.next.core.agent.TouchFit
import android.content.Context
import android.hardware.display.DisplayManager
import android.os.SystemClock
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import ai.sol.next.i18n.solTr
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlin.math.*

/** A single disposable, empty display, independent of the user's running apps. */
internal object VirtualCalibration {
    private val lock=Mutex()
    private const val TOTAL=54
    private val kinds=VirtualInputProfile.Kind.entries
    internal fun empty(app:SolNextApp)=!app.session.isActiveTaskRunning() &&
        !app.dualDriver.hasShellVirtualDisplay() && app.vscreenPool.snapshot.value.slots.isEmpty()
    internal suspend fun run(
        app:SolNextApp,context:Context,canContinue:()->Boolean={true},english:Boolean=false,
        update:(CalibrationFrame)->Unit,
    ):CalibrationFrame {
        check(lock.tryLock())
        val store=app.touchCalibration
        val user=app.archiveOwnerKey()
        var sandbox:SolVirtualDisplay?=null
        var pad:VirtualTouchProbe?=null
        fun tr(zh:String,en:String)=if(english)en else zh
        try {
            check(empty(app) && canContinue())
            val dm=checkNotNull(app.getSystemService(DisplayManager::class.java))
            val shell=checkNotNull(app.bgHelper.currentShell())
            val spec=withContext(Dispatchers.IO){app.dualDriver.calibrationSpec()}
            val title=tr("虚拟屏校准","Virtual display calibration")
            val vd=withContext(Dispatchers.IO) {
                SolVirtualDisplay(shell,spec.first,spec.second,spec.third,dm,2,store,measurementOnly=true).also {sandbox=it}
            }
            check(vd.displayId>0)
            val receiver=VirtualTouchProbe.open(context,vd)
            pad=receiver
            check(vd.alignFirstGesture())
            val vp=checkNotNull(vd.viewportFlow.value)
            val width=vp.inputWidth
            val height=vp.inputHeight
            val scale=vd.dpi/160f
            val mapper=checkNotNull(vd.adaptiveInput)
            val pending=linkedMapOf<String,TouchFit.Report>()
            val resets=linkedSetOf<String>()
            var frame=CalibrationFrame(title,tr("确认独立屏幕","Checking the display"),1,TOTAL,width,height,vd.dpi)
            update(frame)
            fun key(k:VirtualInputProfile.Kind)=mapper.key(width,height,vp.rotation,k)
            suspend fun ready() {
                currentCoroutineContext().ensureActive()
                check(empty(app) && canContinue() && app.archiveOwnerKey()==user &&
                    vd.aliveCached && vd.viewportFlow.value==vp && app.bgHelper.connected.value)
            }
            fun point(x:Float,y:Float,id:Int=0)=CalibrationMark(id,x/(width-1),y/(height-1))
            val target=ArrayList<CalibrationMark>()
            val actual=ArrayList<CalibrationMark>()
            val raw=mutableListOf<TouchFit.Sample>()
            val tapKey=key(VirtualInputProfile.Kind.TAP)
            val old=ArrayList<Double>()
            val candidate=ArrayList<Double>()
            suspend fun visit(x:Int,y:Int,stage:String):TouchFit.Sample {
                ready()
                val start=SystemClock.uptimeMillis()
                val hit=receiver.tap(x,y)
                val dx=hypot(hit.first-x,hit.second-y).toDouble()
                target+=point(x.toFloat(),y.toFloat())
                actual+=point(hit.first,hit.second)
                frame=frame.copy(stage=stage,step=frame.step+1,expected=target.toList(),actual=actual.toList(),
                    elapsedMs=SystemClock.uptimeMillis()-start,errorPx=dx,worstPx=max(frame.worstPx ?: 0.0,dx))
                update(frame)
                return TouchFit.Sample(hit.first,hit.second,x.toFloat(),y.toFloat())
            }
            mapper.test(null)
            repeat(20){i->
                raw+=visit(((.14+(i%5)*.18)*(width-1)).roundToInt(),((.16+(i/5)*.22)*(height-1)).roundToInt(),
                    tr("点按 · 采样与留出验证","Tap · sample and holdout"))
            }
            val hasExistingTap=withContext(Dispatchers.IO){store.has(tapKey)}
            val fit=withContext(Dispatchers.Default){store.measure(tapKey,raw,scale)}
            fun rms(e:List<Double>)=sqrt(e.sumOf{it*it}/e.size)
            repeat(4) {i->
                val x=((.23+.54*(i%2))*(width-1)).roundToInt()
                val y=((.27+.43*(i/2))*(height-1)).roundToInt()
                for(proposed in listOf(i%2==0,i%2!=0)) {
                    if(proposed)mapper.test(fit.takeIf{it.accepted}) else mapper.original()
                    val s=visit(x,y,tr("点按 · 同点对照","Tap · paired checks"))
                    (if(proposed)candidate else old).add(hypot(s.x-x,s.y-y).toDouble())
                }
            }
            when(TouchAdaptationPolicy.evaluateTapCheck(fit.accepted,hasExistingTap,old,candidate,scale).action) {
                TouchAdaptationPolicy.CalibrationAction.APPLY_CANDIDATE -> pending[tapKey]=fit
                TouchAdaptationPolicy.CalibrationAction.RESET_STALE_PROFILE -> resets+=tapKey
                TouchAdaptationPolicy.CalibrationAction.KEEP_EXISTING -> Unit
            }
            val cases=receiver.standardCases()
            var validGroups=0
            for(kind in listOf(VirtualInputProfile.Kind.PATH,VirtualInputProfile.Kind.MULTI)) {
                val group=cases.filter{(it.tracks.size>1)==(kind==VirtualInputProfile.Kind.MULTI)}
                check(group.size>=10)
                val label=if(kind==VirtualInputProfile.Kind.PATH)tr("单指路径","Path") else tr("多指协同","Multi-touch")
                var complete=true
                suspend fun measure(i:Int,phase:String):MotionFit.Trial {
                    ready()
                    val t=SystemClock.uptimeMillis()
                    val result=receiver.trace(group[i].tracks)
                    val trial=result.trial
                    val intended=trial.expected.map{point(it.x,it.y,it.id)}
                    val received=trial.received.map{point(it.x,it.y,it.id)}
                    val errors=trial.expected.filter { it.action=="UP" }.mapNotNull { expected->
                        val hit=trial.received.lastOrNull{it.id==expected.id && it.action=="UP"}
                        hit?.let{hypot(it.x-expected.x,it.y-expected.y).toDouble()}
                    }
                    val error=errors.takeIf{it.isNotEmpty() && result.complete}?.let(::rms)
                    complete=complete && result.injectionAccepted && result.complete
                    frame=frame.copy(stage=label+" · "+phase+"  "+(i+1),step=frame.step+1,
                        expected=intended,actual=received,elapsedMs=SystemClock.uptimeMillis()-t,errorPx=error,
                        worstPx=if(error==null)frame.worstPx else max(frame.worstPx ?: 0.0,errors.max()))
                    update(frame)
                    return trial
                }
                mapper.test(null)
                val training=(0..7).map{measure(it,tr("测量","Measure"))}
                val model=withContext(Dispatchers.Default){MotionFit.fit(training,scale)}
                val a=ArrayList<MotionFit.Trial>()
                val b=ArrayList<MotionFit.Trial>()
                for(i in 8..9) {
                    for(proposed in listOf(i==9,i==8)){
                        if(proposed)mapper.test(model.spatial?.takeIf { model.accepted }) else mapper.original()
                        (if(proposed)b else a).add(measure(i,if(proposed)"B" else "A"))
                    }
                }
                val kindKey=key(kind)
                val hasExistingKind=withContext(Dispatchers.IO){store.has(kindKey)}
                val spatial=model.spatial
                if(complete)validGroups++
                if(complete && model.accepted && spatial!=null && spatial.accepted && MotionFit.compare(a,b,scale)) {
                    pending[kindKey]=spatial
                } else if(complete && !model.accepted && hasExistingKind && MotionFit.compare(a,b,scale)) {
                    resets+=kindKey
                }
            }
            ready()
            var resetCount=0
            for(id in resets) {
                ready()
                withContext(Dispatchers.IO){store.reset(id)}
                resetCount++
            }
            var saved=0
            for((id,report) in pending) {
                ready()
                if(withContext(Dispatchers.IO){store.save(id,report)})saved++
            }
            val updated=saved+resetCount
            val note=when {
                validGroups<2 -> tr("存在未完整接收的轨迹，该类保留原参数。","Incomplete traces kept their previous settings.")
                updated==0 -> tr("未发现优于原配置的校正，保留原参数。","No better correction found. Kept original settings.")
                resetCount>0 && saved==0 -> tr("已清除过期的旧校准参数，恢复精准原坐标。","Cleared stale calibration profiles and restored raw coordinates.")
                else -> tr("通过对照的校正已启用，其余保留原参数。","Only improvements were applied.")
            }
            frame=frame.copy(step=TOTAL,stage=tr("实测结束","Checks complete"),finished=true,
                outcome=note+"  "+updated+"/"+kinds.size)
            update(frame)
            return frame
        } finally {
            withContext(NonCancellable) {
                runCatching{pad?.close()}
                withContext(Dispatchers.IO){runCatching{sandbox?.destroy()}}
            }
            lock.unlock()
        }
    }
}


/** Runs once per account/geometry after the wireless helper is ready. Failure never becomes a pass. */
@Composable internal fun VirtualTouchCheck(app:SolNextApp,afterPermissions:Boolean=false,mainReady:Boolean=true) {
    if (!TouchAdaptationPolicy.ADAPTIVE_CALIBRATION_ENABLED) return
    val connected by app.bgHelper.connected.collectAsState()
    val context=LocalContext.current
    val view=LocalView.current
    val account by app.auth.account.collectAsState()
    val scope=rememberCoroutineScope()
    val en=!ai.sol.next.i18n.LocalSolLanguage.current.code.startsWith("zh")
    fun t(zh:String,english:String)=if(en)english else zh
    var spec by remember(connected,account?.uid){mutableStateOf<Triple<Int,Int,Int>?>(null)}
    val prefs=remember {app.getSharedPreferences("vd_calibration_v2",Context.MODE_PRIVATE)}
    val currentBuild=BuildConfig.VERSION_CODE
    var feedback by remember {mutableStateOf("")}
    var show by remember(connected,account?.uid,currentBuild){mutableStateOf(false)}
    var sessionDismissed by remember(connected,account?.uid,currentBuild){mutableStateOf(false)}
    var current by remember(connected,account?.uid,spec) {mutableStateOf<CalibrationFrame?>(null)}
    val width=spec?.first ?: 0
    val height=spec?.second ?: 0
    val density=spec?.third ?: 0
    val marker=remember(spec,account?.uid){app.touchCalibration.key(-2,width,height,0,"vd-checked-"+density)}
    LaunchedEffect(connected,mainReady,account?.uid) {
        if(!connected || !mainReady)return@LaunchedEffect
        spec=withContext(Dispatchers.IO){app.dualDriver.calibrationSpec()}
    }
    if(afterPermissions && connected && spec!=null && mainReady && !show && !sessionDismissed &&
        !TouchAdaptationPolicy.isCompletedForBuild(prefs,marker,currentBuild)) {
        val pool by app.vscreenPool.snapshot.collectAsState()
        val active by app.dualDriver.virtualPreviewSource.collectAsState()
        LaunchedEffect(marker,currentBuild,pool.slots.isEmpty(),active) {
            if(VirtualCalibration.empty(app))show=true
        }
    }
    if(!afterPermissions) {
        Text(t("虚拟屏与复杂手势","Virtual display and gestures"),style=MaterialTheme.typography.titleMedium)
        Text(if(connected)t("在独立测试屏测量点按、变向拖动与多指轨迹。","Measure taps, turns and multi-touch on an isolated test display.")
            else t("连接无线调试助手后可用。","Connect the wireless debugging helper first."))
        Row {
            Button(enabled=connected && spec!=null,onClick={
                if(VirtualCalibration.empty(app)){current=null;show=true}
                else feedback=t("请先结束操作并关闭使用中的虚拟屏。","Close active virtual displays before testing.")
            }){Text(t("实测虚拟屏","Run check"))}
            TextButton(enabled=spec!=null && !show,onClick={
                scope.launch {
                    withContext(Dispatchers.IO) {
                        val map=VirtualInputProfile(app.touchCalibration,density)
                        for(kind in VirtualInputProfile.Kind.entries)for(rot in 0..3) {
                            val sideways=rot%2!=0
                            app.touchCalibration.reset(map.key(if(sideways)height else width,if(sideways)width else height,rot,kind))
                        }
                    }
                    feedback=t("已还原当前规格的虚拟屏","Current display profile reset")
                }
            }){Text(t("还原","Reset"))}
        }
        if(feedback.isNotBlank())Text(feedback)
    }
    if(!show || spec==null)return
    val starting=CalibrationFrame(t("虚拟屏校准","Virtual display"),t("准备独立测试屏","Preparing test surface"),0,54,width,height,density)
    fun dismiss() {
        if(afterPermissions && current?.finished!=true) {
            TouchAdaptationPolicy.markCompletedForBuild(prefs,marker,currentBuild)
        }
        sessionDismissed=true
        show=false
    }
    Dialog(onDismissRequest=::dismiss,properties=DialogProperties(usePlatformDefaultWidth=false,dismissOnClickOutside=false)) {
        CalibrationTelemetry(current ?: starting,::dismiss,Modifier.fillMaxWidth(.97f).fillMaxHeight(.94f))
    }
    LaunchedEffect(show,marker,currentBuild) {
        try {
            val result=VirtualCalibration.run(app,context,{show && view.isAttachedToWindow},en){current=it}
            feedback=result.outcome
            TouchAdaptationPolicy.markCompletedForBuild(prefs,marker,currentBuild)
            if(afterPermissions){delay(1350);show=false}
        } catch(_:Exception) {
            currentCoroutineContext().ensureActive()
            val note=t("检测中断，未启用待验证参数，可在触控体检重试。","Check interrupted. Unverified settings were not applied.")
            current=(current ?: starting).copy(stage=t("保留原配置","Original profile kept"),finished=true,outcome=note)
            feedback=note
        }
    }
}
