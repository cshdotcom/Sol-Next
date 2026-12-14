package ai.sol.next.os

import ai.sol.next.SolNextApp
import ai.sol.next.core.agent.TouchFit
import ai.sol.next.i18n.LocalSolLanguage
import ai.sol.next.i18n.LocalSolStrings
import ai.sol.next.i18n.SolZeroBlindspotLocalizer
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.view.Display
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.hypot

/** One translation per physical DOWN. Moving through a non-uniform fit cannot bend a swipe. */
internal class PersonalFingerOffsets {
    private val shifts=HashMap<Long,Offset>()
    fun down(id:Long,point:Offset,correct:(Offset)->Offset):Offset {
        val fixed=correct(point)
        val shift=if(fixed.x.isFinite() && fixed.y.isFinite())fixed-point else Offset.Zero
        shifts[id]=shift
        return point+shift
    }
    fun point(id:Long,point:Offset):Offset=point+(shifts[id] ?: Offset.Zero)
    fun remove(id:Long){shifts.remove(id)}
    fun clear(){shifts.clear()}
}

internal class PersonalTouchCoordinates(
    private val app:SolNextApp?,val key:String,private val maxOffsetPx:Float,
) {
    var layout:LayoutCoordinates?=null
    fun correctDown(point:Offset):Offset {
        if (!TouchAdaptationPolicy.ADAPTIVE_CALIBRATION_ENABLED) return point
        val placed=layout?.takeIf {it.isAttached} ?: return point
        val service=app?.touchCalibration ?: return point
        val raw=placed.localToScreen(point)
        if(!raw.x.isFinite() || !raw.y.isFinite())return point
        val fixed=service.correct(key,raw.x,raw.y)
        if(!fixed.first.isFinite() || !fixed.second.isFinite() ||
            hypot(fixed.first-raw.x,fixed.second-raw.y)>maxOffsetPx)return point
        return placed.screenToLocal(Offset(fixed.first,fixed.second))
    }
}

private data class FingerScreen(val display:Int,val width:Int,val height:Int,val rotation:Int)
@Composable private fun fingerScreen():FingerScreen {
    val view=LocalView.current
    val configuration=LocalConfiguration.current
    val context=LocalContext.current
    fun read():FingerScreen {
        val display=view.display
        val point=Point()
        @Suppress("DEPRECATION")
        display?.getRealSize(point)
        return FingerScreen(display?.displayId ?: Display.DEFAULT_DISPLAY,
            point.x.takeIf {it>0} ?: context.resources.displayMetrics.widthPixels,
            point.y.takeIf {it>0} ?: context.resources.displayMetrics.heightPixels,display?.rotation ?: 0)
    }
    var screen by remember(view){mutableStateOf(read())}
    LaunchedEffect(configuration){screen=read()}
    DisposableEffect(view) {
        val manager=context.getSystemService(DisplayManager::class.java)
        val listener=object:DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId:Int) {if(view.display?.displayId==displayId)screen=read()}
            override fun onDisplayRemoved(displayId:Int) {if(screen.display==displayId)screen=read()}
            override fun onDisplayChanged(displayId:Int) {if(view.display?.displayId==displayId)screen=read()}
        }
        manager?.registerDisplayListener(listener,Handler(Looper.getMainLooper()))
        onDispose {manager?.unregisterDisplayListener(listener)}
    }
    return screen
}

@Composable internal fun rememberPersonalTouchCoordinates(app:SolNextApp?):PersonalTouchCoordinates {
    val screen=fingerScreen()
    val density=LocalDensity.current.density
    val account=app?.auth?.account?.collectAsState()?.value?.uid
    val key=app?.touchCalibration?.key(screen.display,screen.width,screen.height,screen.rotation,"finger").orEmpty()
    return remember(app,account,key,density){PersonalTouchCoordinates(app,key,23f*density)}
}

@Composable fun PersonalTouchPanel(app:SolNextApp) {
    val language=LocalSolLanguage.current
    val strings=LocalSolStrings.current
    fun tr(c:String,e:String)=SolZeroBlindspotLocalizer.tr(language,c,e,strings)
    if (!TouchAdaptationPolicy.ADAPTIVE_CALIBRATION_ENABLED) {
        Text(tr("原生 1:1 精准触控","Native 1:1 precision touch"),style=MaterialTheme.typography.titleMedium)
        Text(
            tr(
                "已关闭触控偏移自适应校准，全程采用原生 1:1 像素坐标、遮挡避让安全点与亚像素轨迹引擎，避免校准误差偏移。",
                "Adaptive touch warp is disabled. Using pure 1:1 native pixel coordinates, occlusion-safe hit points, and sub-pixel gesture trajectories.",
            ),
        )
        return
    }
    val screen=fingerScreen()
    val density=LocalDensity.current.density
    val account by app.auth.account.collectAsState()
    val key=remember(screen,account?.uid){app.touchCalibration.key(screen.display,screen.width,screen.height,screen.rotation,"finger")}
    val scope=rememberCoroutineScope()
    var open by remember(key){mutableStateOf(false)}
    var revision by remember(key){mutableIntStateOf(0)}
    var notice by remember(key){mutableStateOf("")}
    val enabled=remember(key,revision){app.touchCalibration.has(key)}
    Text(tr("个人触点校准","Personal touch calibration"),style=MaterialTheme.typography.titleMedium)
    Text(tr("为当前账号、这部手机和屏幕方向测量手指落点。仅修正你在小窗和多屏里亲手触摸的位置。","Measure finger placement for this account, phone and orientation. This applies only to your manual touches in the picture-in-picture and multi-screen views."))
    Text(if(enabled)tr("当前方向已启用个人校准","Calibration is enabled for this orientation") else tr("尚未启用个人校准","Personal calibration is not enabled"))
    Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
        Button(onClick={open=true}){Text(tr("开始20点校准","Start 20-point calibration"))}
        OutlinedButton(enabled=enabled,onClick={scope.launch {
            withContext(Dispatchers.IO){app.touchCalibration.reset(key)}
            revision++;notice=tr("已恢复原始触点。","Original touch positions restored.")
        }}){Text(tr("重置","Reset"))}
    }
    if(notice.isNotEmpty())Text(notice)
    AutomaticTouchCheck(app)
    if(open) PersonalTouchDialog(app,key,density,onClose={open=false},onSaved={
        revision++;notice=tr("个人校准已启用，下次手指按下时生效。","Personal calibration is enabled for your next touch.");open=false
    })
}

@Composable private fun PersonalTouchDialog(app:SolNextApp,key:String,density:Float,onClose:()->Unit,onSaved:()->Unit) {
    val language=LocalSolLanguage.current
    val strings=LocalSolStrings.current
    fun tr(c:String,e:String)=SolZeroBlindspotLocalizer.tr(language,c,e,strings)
    val scope=rememberCoroutineScope()
    var samples by remember(key){mutableStateOf(emptyList<TouchFit.Sample>())}
    var report by remember(key){mutableStateOf<TouchFit.Report?>(null)}
    var notice by remember(key){mutableStateOf("")}
    var busy by remember(key){mutableStateOf(false)}
    var layout by remember {mutableStateOf<LayoutCoordinates?>(null)}
    var lastTap by remember(key){mutableStateOf<Offset?>(null)}
    val primary=MaterialTheme.colorScheme.primary
    val validation=MaterialTheme.colorScheme.tertiary
    val marker=MaterialTheme.colorScheme.secondary
    fun target(index:Int,width:Int,height:Int):Offset {
        val margin=23f*density*1.4f
        val left=margin.coerceAtMost(width*.18f)
        val top=margin.coerceAtMost(height*.18f)
        return Offset(left+(width-2*left)*(index%5)/4f,top+(height-2*top)*(index/5)/3f)
    }
    Dialog(onDismissRequest={if(!busy)onClose()},properties=DialogProperties(usePlatformDefaultWidth=false,decorFitsSystemWindows=false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).padding(16.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
                    Text(tr("手指触点 ${samples.size}/20","Finger placement ${samples.size}/20"),style=MaterialTheme.typography.titleLarge)
                    TextButton(enabled=!busy,onClick=onClose){Text(tr("关闭","Close"))}
                }
                Text(tr("自然点按亮起的圆心。共20点，其中5点独立验证。保持平时握持方式。","Tap each highlighted centre naturally. Five of the 20 points independently validate the fit. Hold the phone as you normally do."))
                Text(if(samples.size<20 && (samples.size+1)%4==0)tr("当前为独立验证点","Independent validation point") else tr("当前为校准点","Calibration point"),color=if((samples.size+1)%4==0)validation else primary)
                Canvas(Modifier.fillMaxWidth().weight(1f).background(MaterialTheme.colorScheme.surfaceVariant)
                    .onGloballyPositioned {layout=it}.pointerInput(key) {
                        awaitEachGesture {
                            val down=awaitFirstDown(requireUnconsumed=false)
                            val index=samples.size
                            if(index>=20)return@awaitEachGesture
                            val placed=layout?.takeIf {it.isAttached} ?: return@awaitEachGesture
                            val localTarget=target(index,size.width,size.height)
                            val rawTarget=placed.localToScreen(localTarget)
                            val raw=placed.localToScreen(down.position)
                            val original=down.position
                            var clean=true
                            down.consume()
                            while(true) {
                                val event=awaitPointerEvent()
                                if(event.changes.size>1)clean=false
                                val finger=event.changes.firstOrNull {it.id==down.id} ?: break
                                if((finger.position-original).getDistance()>viewConfiguration.touchSlop)clean=false
                                finger.consume()
                                if(!finger.pressed) {
                                    if(event.type!=androidx.compose.ui.input.pointer.PointerEventType.Release)clean=false
                                    break
                                }
                            }
                            if(!clean || !raw.x.isFinite() || !raw.y.isFinite() ||
                                !rawTarget.x.isFinite() || !rawTarget.y.isFinite() ||
                                (raw-rawTarget).getDistance()>23f*density) {
                                notice=tr("这次离圆心较远或发生移动，请重试当前点。","That touch was too far from the centre or moved. Try this point again.")
                            } else {
                                notice="";lastTap=original
                                val next=samples+TouchFit.Sample(raw.x,raw.y,rawTarget.x,rawTarget.y)
                                samples=next
                                if(next.size==20) {
                                    report=runCatching {app.touchCalibration.measure(key,next,density)}.getOrNull()
                                    if(report==null)notice=tr("账号或屏幕状态已改变，请重新校准。","The account or screen changed. Please calibrate again.")
                                }
                            }
                        }
                    }) {
                    repeat(20) {i->
                        val center=target(i,size.width.toInt(),size.height.toInt())
                        val color=if((i+1)%4==0)validation else primary
                        val active=i==samples.size
                        drawCircle(color.copy(alpha=if(active).18f else .06f),23f*density,center)
                        if(active)drawCircle(color,23f*density,center,style=Stroke(2f*density))
                        drawCircle(color.copy(alpha=if(active)1f else .35f),if(active)4f*density else 2f*density,center)
                    }
                    lastTap?.let {drawCircle(marker,2f*density,it)}
                }
                if(notice.isNotEmpty())Text(notice,style=MaterialTheme.typography.bodySmall)
                report?.let {result->
                    Text(tr("独立验证误差 ${String.format(Locale.ROOT,"%.2f",result.before)} → ${String.format(Locale.ROOT,"%.2f",result.after)} px","Validation error ${String.format(Locale.ROOT,"%.2f",result.before)} → ${String.format(Locale.ROOT,"%.2f",result.after)} px"))
                    Text(result.reason)
                    if(!result.accepted)Text(tr("本次结果未启用，已保存的个人校准保持不变。","This result is not enabled. Any saved personal calibration remains in place."))
                    Button(enabled=result.accepted && !busy,onClick={busy=true;scope.launch {
                        val saved=withContext(Dispatchers.IO){app.touchCalibration.save(key,result)}
                        busy=false
                        if(saved)onSaved() else notice=tr("未能保存，请核对账号后重新校准。","Could not save. Check the account and calibrate again.")
                    }}){Text(tr("确认启用个人校准","Confirm and enable calibration"))}
                }
                OutlinedButton(enabled=!busy,onClick={samples=emptyList();report=null;notice="";lastTap=null}){Text(tr("重新测量","Measure again"))}
            }
        }
    }
}
