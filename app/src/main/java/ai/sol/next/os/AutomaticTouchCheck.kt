package ai.sol.next.os

import ai.sol.next.BuildConfig
import ai.sol.next.SolNextApp
import ai.sol.next.core.agent.TouchFit
import ai.sol.next.i18n.solTr
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Point
import android.view.MotionEvent
import android.view.View
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.*
import java.util.Locale
import kotlin.math.*

/** Everything sent during a check lands on this non-interactive view inside Sol. */
internal class CalibrationPad(context:Context):View(context) {
    private var pending:CompletableDeferred<Pair<Float,Float>>?=null
    private val paint=Paint(Paint.ANTI_ALIAS_FLAG)
    private val origin=IntArray(2)
    private var point:Pair<Float,Float>?=null
    private val hits=mutableListOf<Pair<Float,Float>>()
    fun accepts(x:Float,y:Float):Boolean {
        if(!isAttachedToWindow || !isShown || !hasWindowFocus() || width<=0 || height<=0 || !x.isFinite() || !y.isFinite())return false
        getLocationOnScreen(origin)
        val margin=12*resources.displayMetrics.density
        return (x-origin[0]) in margin..(width-margin) && (y-origin[1]) in margin..(height-margin)
    }
    override fun onTouchEvent(e:MotionEvent):Boolean {
        val target=point
        if(e.actionMasked==MotionEvent.ACTION_DOWN && target!=null) {
            val error=hypot(e.rawX-target.first,e.rawY-target.second)
            if(e.pointerCount==1 && error<=TouchAdaptationPolicy.maxSampleErrorPx(resources.displayMetrics.density) &&
                (e.flags and MotionEvent.FLAG_WINDOW_IS_OBSCURED)==0)
                {
                    hits.add(e.x to e.y)
                    invalidate()
                    pending?.complete(e.rawX to e.rawY)
                }
            else pending?.completeExceptionally(IllegalStateException("interrupted"))
        }
        return true
    }
    override fun onDraw(canvas:Canvas) {
        super.onDraw(canvas)
        val d=resources.displayMetrics.density
        paint.color=0x224161a0
        paint.strokeWidth=d
        for(i in 0..10)canvas.drawLine(i*width/10f,0f,i*width/10f,height.toFloat(),paint)
        for(i in 0..12)canvas.drawLine(0f,i*height/12f,width.toFloat(),i*height/12f,paint)
        paint.color=0xff168873.toInt()
        for(hit in hits)canvas.drawCircle(hit.first,hit.second,3.8f*d,paint)
        val p=point ?: return
        getLocationOnScreen(origin)
        val x=p.first-origin[0]
        val y=p.second-origin[1]
        paint.color=0x336891FF
        canvas.drawCircle(x,y,14f*d,paint)
        paint.color=0xff486ED9.toInt()
        canvas.drawCircle(x,y,5f*d,paint)
    }
    suspend fun receive(x:Float,y:Float):Pair<Float,Float> {
        check(accepts(x,y))
        val result=CompletableDeferred<Pair<Float,Float>>()
        pending=result
        point=x to y
        invalidate()
        try {
            check(SolOsAccessibilityService.instance?.sampleCalibrationTap(this,x,y)==true)
            return checkNotNull(withTimeoutOrNull(700) {result.await()})
        } finally { pending=null;point=null;invalidate() }
    }
}

@Suppress("DEPRECATION")
private fun profile(app:SolNextApp,view:View):String? {
    val display=view.display ?: return null
    val size=Point().also { display.getRealSize(it) }
    return app.touchCalibration.key(display.displayId,size.x,size.y,display.rotation,"accessibility")
}

private fun px(value:Double)=String.format(Locale.ROOT,"%.2f px",value)

@Composable internal fun AutomaticTouchCheck(
    app:SolNextApp,
    afterPermissions:Boolean=false,
    accessibilityReady:Boolean=true,
) {
    if (!TouchAdaptationPolicy.ADAPTIVE_CALIBRATION_ENABLED) return
    val view=LocalView.current
    val account by app.auth.account.collectAsState()
    val config=androidx.compose.ui.platform.LocalConfiguration.current
    val key=remember(view,account?.uid,config){profile(app,view)} ?: return
    val prefs=remember{ app.getSharedPreferences("input_checks_v1",Context.MODE_PRIVATE) }
    val currentBuild=BuildConfig.VERSION_CODE
    var open by remember(key,currentBuild){mutableStateOf(false)}
    var proceed by remember(key,currentBuild){mutableStateOf(TouchAdaptationPolicy.isCompletedForBuild(prefs,key,currentBuild))}
    VirtualTouchCheck(app,afterPermissions,mainReady=!afterPermissions || !accessibilityReady || (proceed && !open))
    var result by remember(key){mutableStateOf("")}
    val scope=rememberCoroutineScope()
    if(afterPermissions) {
        LaunchedEffect(key,currentBuild,accessibilityReady) {
            if(accessibilityReady && !TouchAdaptationPolicy.isCompletedForBuild(prefs,key,currentBuild) && !app.session.isActiveTaskRunning())open=true
        }
    } else {
        Text(solTr("系统触点自适应","Device touch calibration"),style=MaterialTheme.typography.titleMedium)
        Text(solTr("在本页测量系统手势。检测只作用于 Sol 测试区。","Measure system gestures inside Sol’s test pad."))
        Row {
            Button(onClick={open=true}){Text(solTr("重新检测","Test again"))}
            TextButton(onClick={
                scope.launch {
                    withContext(Dispatchers.IO){app.touchCalibration.reset(key)}
                    result="已恢复原始坐标 / Original coordinates restored"
                }
            }){Text(solTr("还原","Reset"))}
        }
        if(result.isNotBlank())Text(result)
    }
    if(!open)return
    var pad by remember(key){ mutableStateOf<CalibrationPad?>(null) }
    var steps by remember(key){mutableIntStateOf(0)}
    var area by remember(key){mutableStateOf("")}
    var summary by remember(key){mutableStateOf("")}
    var finished by remember(key){mutableStateOf(false)}
    val checkInfo=solTr("正在检查屏幕和无障碍服务","Checking display and accessibility")
    val sample=solTr("测量实际触点","Measuring touch points")
    val verify=solTr("比较原配置与候选配置","Comparing with the current profile")
    val noChange=solTr("保留原配置","Kept current profile")
    val saved=solTr("验证改善，已在此屏应用","Verified improvement applied")
    val resetStale=solTr("已清除过期偏移，恢复原坐标","Cleared stale offset and restored original coordinates")
    val paused=solTr("检测中止，原配置未变。可以在触控体检重试。","Check interrupted. Original settings retained. Retry in Touch accuracy.")
    fun close() {
        if(!finished && afterPermissions)TouchAdaptationPolicy.markCompletedForBuild(prefs,key,currentBuild)
        // Skipping or interrupting the main pad never disables the independent virtual check.
        proceed=true
        open=false
    }
    Dialog(onDismissRequest=::close,properties=DialogProperties(dismissOnClickOutside=false,usePlatformDefaultWidth=false)) {
        Surface(Modifier.fillMaxWidth(.97f).fillMaxHeight(.92f).testTag("sol-device-calibration"),
            shape=MaterialTheme.shapes.extraLarge) {
            Column(Modifier.padding(18.dp),verticalArrangement=Arrangement.spacedBy(10.dp)){
                Text(solTr("适配这台手机","Calibrating your device"),style=MaterialTheme.typography.headlineSmall)
                Text(if(finished)summary else when{steps==0->checkInfo;steps<=20->sample;else->verify})
                LinearProgressIndicator(progress={steps/38f},modifier=Modifier.fillMaxWidth().height(7.dp))
                Text("$steps / 38  ·  "+area,style=MaterialTheme.typography.labelMedium)
                AndroidView(factory={CalibrationPad(it).also{v->pad=v}},modifier=Modifier.fillMaxWidth().weight(1f))
                if(!finished)Text(solTr("无需手动点击。仅测量蓝点所在的测试区，不会操作其他应用。","No taps needed. Measurements stay inside the blue test area."))
                TextButton(onClick=::close){Text(if(finished)solTr("完成","Done") else solTr("跳过","Skip"))}
            }
        }
    }
    LaunchedEffect(key,pad) {
        val target=pad ?: return@LaunchedEffect
        try{
            check(withTimeoutOrNull(2500L){while(!target.hasWindowFocus() || target.width==0 || target.height==0)delay(24);true}==true)
            val origin=IntArray(2).also(target::getLocationOnScreen)
            val w=target.width
            val h=target.height
            val scale=target.resources.displayMetrics.density
            val hz=target.display?.refreshRate?.roundToInt() ?: 0
            area="Android "+android.os.Build.VERSION.SDK_INT+" · "+w+"×"+h+" · "+hz+" Hz"
            val service=app.touchCalibration
            fun owns():Boolean {
                val now=IntArray(2).also(target::getLocationOnScreen)
                return open && target.hasWindowFocus() && target.width==w && target.height==h &&
                    now.contentEquals(origin) && profile(app,target)==key && !app.session.isActiveTaskRunning()
            }
            app.session.deviceLabels()
            steps=1
            val raw=ArrayList<TouchFit.Sample>()
            repeat(20) {i->
                check(owns())
                val x=(origin[0]+w*((i%5)+.5f)/5f)
                val y=(origin[1]+h*((i/5)+.5f)/4f)
                val got=target.receive(x,y)
                raw+=TouchFit.Sample(got.first,got.second,x,y)
                steps++
            }
            val hasExisting=withContext(Dispatchers.IO){service.has(key)}
            val proposal=withContext(Dispatchers.Default){service.measure(key,raw,scale)}
            val maxShift=TouchAdaptationPolicy.maxShiftPx(scale)+1f
            val old=ArrayList<Double>()
            val trial=ArrayList<Double>()
            for(i in 0 until 8) {
                val x=origin[0]+w*(.15f+(i%4)*.225f)
                val y=origin[1]+h*(.29f+(i/4)*.42f)
                val base=service.correct(key,x,y)
                val candidate=if(proposal.accepted)TouchFit.correct(proposal,x,y) else x to y
                for(isCandidate in listOf(i%2==0,i%2!=0)) {
                    check(owns())
                    val tap=if(isCandidate)candidate else base
                    check(hypot(tap.first-x,tap.second-y)<=maxShift)
                    val got=target.receive(tap.first,tap.second)
                    val errors=if(isCandidate)trial else old
                    errors+=hypot((got.first-x).toDouble(),(got.second-y).toDouble())
                    steps++
                }
            }
            check(owns())
            val verdict=TouchAdaptationPolicy.evaluateTapCheck(
                proposalAccepted = proposal.accepted,
                hasExistingProfile = hasExisting,
                baselineErrors = old,
                candidateErrors = trial,
                density = scale,
            )
            val outcomeNote=when(verdict.action) {
                TouchAdaptationPolicy.CalibrationAction.APPLY_CANDIDATE -> {
                    val committed=withContext(Dispatchers.IO){service.save(key,proposal)}
                    if(committed) saved+" · RMS "+px(verdict.baselineRms)+" → "+px(verdict.candidateRms)
                    else noChange+" · RMS "+px(verdict.baselineRms)+" → "+px(verdict.baselineRms)
                }
                TouchAdaptationPolicy.CalibrationAction.RESET_STALE_PROFILE -> {
                    withContext(Dispatchers.IO){service.reset(key)}
                    resetStale+" · RMS "+px(verdict.baselineRms)+" → "+px(verdict.candidateRms)
                }
                TouchAdaptationPolicy.CalibrationAction.KEEP_EXISTING -> {
                    noChange+" · RMS "+px(verdict.baselineRms)+" → "+px(verdict.baselineRms)
                }
            }
            summary=outcomeNote
            result=summary
            TouchAdaptationPolicy.markCompletedForBuild(prefs,key,currentBuild)
            steps=38
            finished=true
            proceed=true
            if(afterPermissions){delay(1100);open=false}
        }catch(cancel:CancellationException){throw cancel}
        catch(_:Exception){summary=paused;result=summary;finished=true}
    }
}
