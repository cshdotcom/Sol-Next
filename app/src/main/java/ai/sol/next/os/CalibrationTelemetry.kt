package ai.sol.next.os

import android.graphics.Paint
import ai.sol.next.i18n.LocalSolLanguage
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale
import kotlin.math.min

internal data class CalibrationMark(val id:Int,val x:Float,val y:Float)
internal data class CalibrationFrame(
    val title:String,val stage:String,val step:Int,val total:Int,val width:Int,val height:Int,val dpi:Int,
    val expected:List<CalibrationMark> = emptyList(),val actual:List<CalibrationMark> = emptyList(),
    val elapsedMs:Long?=null,val errorPx:Double?=null,val worstPx:Double?=null,
    val outcome:String="",val finished:Boolean=false,
)

private data class CalibrationPalette(
    val background:Color,val panel:Color,val ink:Color,val secondary:Color,val line:Color,
    val blue:Color,val received:Color,val deviation:Color,val grid:Color,
)
private fun CalibrationMark.visible()=x.isFinite() && y.isFinite() && x in 0f..1f && y in 0f..1f
private fun measurement(value:Double?)=value?.takeIf {it.isFinite() && it>=0}?.let {String.format(Locale.ROOT,"%.2f",it)} ?: "—"

/** A read-only view of actual calibration telemetry. It never produces or estimates samples. */
@Composable
internal fun CalibrationTelemetry(frame:CalibrationFrame,onClose:()->Unit,modifier:Modifier=Modifier) {
    val chinese=LocalSolLanguage.current.code.startsWith("zh")
    fun text(zh:String,en:String)=if(chinese)zh else en
    val dark=MaterialTheme.colorScheme.background.luminance()<.35f
    val p=remember(dark) {
        if(dark)CalibrationPalette(Color(0xFF101A2B),Color(0xFF162338),Color(0xFFE8EFFC),Color(0xFFA9B9D1),
            Color(0xFF30415A),Color(0xFF8BADFF),Color(0xFF73D8CA),Color(0xFFF0AB86),Color(0xFF273750))
        else CalibrationPalette(Color(0xFFF5F7FB),Color.White,Color(0xFF172B4B),Color(0xFF66758E),
            Color(0xFFDCE3EF),Color(0xFF2654C9),Color(0xFF087F76),Color(0xFFBC673E),Color(0xFFE8EDF5))
    }
    val progress=if(frame.total>0)frame.step.coerceIn(0,frame.total).toFloat()/frame.total else 0f
    val shownProgress by animateFloatAsState(progress,tween(180),label="calibration-progress")
    val stepLabel=if(frame.total>0)"${frame.step.coerceAtLeast(0)} / ${frame.total}" else "—"
    Surface(modifier=modifier.safeDrawingPadding().fillMaxSize().testTag("calibration-telemetry"),color=p.background,
        shape=RoundedCornerShape(26.dp),border=BorderStroke(1.dp,p.line)) {
        BoxWithConstraints {
            val wide=maxWidth>=580.dp || maxWidth>maxHeight*1.3f
            val panelHeight=(maxHeight*.43f).coerceIn(170.dp,360.dp)
            val compact=maxHeight<420.dp
            val margin=if(compact)14.dp else 20.dp
            Column(Modifier.fillMaxSize().padding(margin),verticalArrangement=Arrangement.spacedBy(if(compact)10.dp else 16.dp)) {
                Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.Top,horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                    Box(Modifier.width(3.dp).height(if(compact)38.dp else 46.dp).background(p.blue,RoundedCornerShape(2.dp)))
                    Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(3.dp)) {
                        Text(text("SOL · 输入与显示校准","SOL · INPUT & DISPLAY"),color=p.secondary,
                            fontSize=10.sp,letterSpacing=1.2.sp,fontWeight=FontWeight.Medium,maxLines=1,overflow=TextOverflow.Ellipsis)
                        Text(frame.title.ifBlank {text("触控测量","Touch calibration")},color=p.ink,
                            fontSize=if(compact)19.sp else 23.sp,fontWeight=FontWeight.SemiBold,maxLines=2,overflow=TextOverflow.Ellipsis)
                    }
                    Surface(color=p.blue.copy(alpha=.09f),shape=RoundedCornerShape(10.dp)) {
                        Text(if(frame.finished)text("已结束","FINISHED") else text("测量中","MEASURING"),color=p.blue,
                            fontSize=10.sp,fontWeight=FontWeight.SemiBold,letterSpacing=.5.sp,modifier=Modifier.padding(horizontal=10.dp,vertical=8.dp))
                    }
                }
                Column(verticalArrangement=Arrangement.spacedBy(7.dp)) {
                    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                        Text(frame.stage.ifBlank {text("等待校准步骤","Waiting for a calibration step")},color=p.ink,
                            fontSize=13.sp,maxLines=if(compact)1 else 2,overflow=TextOverflow.Ellipsis,modifier=Modifier.weight(1f).testTag("calibration-stage"))
                        Text(stepLabel,color=p.blue,fontFamily=FontFamily.Monospace,fontSize=12.sp,
                            modifier=Modifier.testTag("calibration-step"))
                    }
                    LinearProgressIndicator(progress={shownProgress},modifier=Modifier.fillMaxWidth().height(3.dp),
                        color=p.blue,trackColor=p.line)
                }
                if(wide) {
                    Row(Modifier.weight(1f).fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(16.dp)) {
                        CoordinatePanel(frame,p,chinese,Modifier.weight(1.15f).fillMaxHeight())
                        Column(Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(10.dp)) {
                            Metrics(frame,p,chinese)
                            MeasurementNote(frame,p,chinese)
                        }
                    }
                } else {
                    Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(12.dp)) {
                        CoordinatePanel(frame,p,chinese,Modifier.fillMaxWidth().height(panelHeight))
                        Metrics(frame,p,chinese)
                        MeasurementNote(frame,p,chinese)
                    }
                }
                HorizontalDivider(color=p.line,thickness=1.dp)
                Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                    Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(2.dp)) {
                        Text(text("实测数据 · 不推算精度","MEASURED DATA"),color=p.secondary,fontSize=10.sp,fontWeight=FontWeight.Medium)
                        Text(text("空白项表示尚未收到回执","Missing values await a receipt"),color=p.secondary,fontSize=10.sp,maxLines=2)
                    }
                    Button(onClick=onClose,shape=RoundedCornerShape(12.dp),contentPadding=PaddingValues(horizontal=22.dp,vertical=11.dp),
                        colors=ButtonDefaults.buttonColors(containerColor=p.blue,contentColor=if(dark)Color(0xFF13233D) else Color.White),
                        modifier=Modifier.heightIn(min=44.dp).testTag("calibration-close")) {
                        Text(text("关闭","Close"),fontWeight=FontWeight.SemiBold,fontSize=13.sp)
                    }
                }
            }
        }
    }
}

@Composable
@OptIn(ExperimentalLayoutApi::class)
private fun CoordinatePanel(frame:CalibrationFrame,p:CalibrationPalette,chinese:Boolean,modifier:Modifier) {
    fun text(zh:String,en:String)=if(chinese)zh else en
    val validExpected=frame.expected.count {it.visible()}
    val validActual=frame.actual.count {it.visible()}
    Surface(modifier=modifier,color=p.panel,shape=RoundedCornerShape(18.dp),border=BorderStroke(1.dp,p.line)) {
        Column(Modifier.fillMaxSize().padding(12.dp),verticalArrangement=Arrangement.spacedBy(7.dp)) {
            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween,verticalAlignment=Alignment.CenterVertically) {
                Text(text("坐标观测 · %","FIELD · %"),color=p.ink,fontSize=11.sp,fontWeight=FontWeight.SemiBold,letterSpacing=.5.sp)
                Text(if(frame.width>0 && frame.height>0)"${frame.width} × ${frame.height} px" else "—",color=p.secondary,
                    fontSize=10.sp,fontFamily=FontFamily.Monospace)
            }
            FlowRow(horizontalArrangement=Arrangement.spacedBy(12.dp),verticalArrangement=Arrangement.spacedBy(3.dp)) {
                Legend(text("预期","Expected"),p.blue,true,p.secondary)
                Legend(text("实收","Received"),p.received,false,p.secondary)
                Legend(text("末点偏差","End offset"),p.deviation,false,p.secondary)
            }
            Box(Modifier.weight(1f).fillMaxWidth(),contentAlignment=Alignment.Center) {
                CalibrationCoordinates(frame,p,Modifier.fillMaxSize().testTag("calibration-coordinate-field"))
                if(validActual==0 && validExpected==0) Text(text("等待设备回传触点","Waiting for device samples"),
                    color=p.secondary,fontSize=12.sp,modifier=Modifier.background(p.panel.copy(alpha=.92f),RoundedCornerShape(8.dp)).padding(10.dp))
            }
            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
                Text(text("采样点 $validActual / $validExpected","Samples $validActual / $validExpected"),color=p.secondary,fontSize=10.sp,
                    fontFamily=FontFamily.Monospace,modifier=Modifier.testTag("calibration-samples"))
                Text(if(frame.dpi>0)"${frame.dpi} dpi" else "— dpi",color=p.secondary,fontFamily=FontFamily.Monospace,fontSize=10.sp)
            }
        }
    }
}

@Composable
private fun Legend(label:String,color:Color,dashed:Boolean,ink:Color) {
    Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(5.dp)) {
        Canvas(Modifier.width(14.dp).height(8.dp)) {
            drawLine(color,Offset(0f,size.height/2),Offset(size.width,size.height/2),strokeWidth=2.dp.toPx(),
                pathEffect=if(dashed)PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(),2.dp.toPx())) else null)
        }
        Text(label,color=ink,fontSize=10.sp)
    }
}

@Composable
private fun Metrics(frame:CalibrationFrame,p:CalibrationPalette,chinese:Boolean) {
    fun text(zh:String,en:String)=if(chinese)zh else en
    BoxWithConstraints(Modifier.fillMaxWidth()) {
    if(maxWidth<220.dp)Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
        Metric(text("触点偏差","POINT OFFSET"),measurement(frame.errorPx),"px",p,Modifier.fillMaxWidth(),"calibration-error")
        Metric(text("最大偏差","MAX OFFSET"),measurement(frame.worstPx),"px",p,Modifier.fillMaxWidth(),"calibration-worst")
        Metric(text("本步测量耗时","THIS STEP"),frame.elapsedMs?.takeIf {it>=0}?.toString() ?: "—","ms",p,Modifier.fillMaxWidth(),"calibration-elapsed")
        Metric(text("有效实收点","RECEIVED"),frame.actual.count {it.visible()}.toString(),text("点","pts"),p,Modifier.fillMaxWidth(),"calibration-count")
    } else Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
        Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            Metric(text("触点偏差","POINT OFFSET"),measurement(frame.errorPx),"px",p,Modifier.weight(1f),"calibration-error")
            Metric(text("最大偏差","MAX OFFSET"),measurement(frame.worstPx),"px",p,Modifier.weight(1f),"calibration-worst")
        }
        Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            Metric(text("本步测量耗时","THIS STEP"),frame.elapsedMs?.takeIf {it>=0}?.toString() ?: "—","ms",p,Modifier.weight(1f),"calibration-elapsed")
            Metric(text("有效实收点","RECEIVED"),frame.actual.count {it.visible()}.toString(),text("点","pts"),p,Modifier.weight(1f),"calibration-count")
        }
    }
    }
}

@Composable
private fun Metric(label:String,value:String,unit:String,p:CalibrationPalette,modifier:Modifier,tag:String) {
    Surface(modifier=modifier.testTag(tag),color=p.panel,shape=RoundedCornerShape(13.dp),border=BorderStroke(1.dp,p.line)) {
        Column(Modifier.padding(horizontal=12.dp,vertical=10.dp),verticalArrangement=Arrangement.spacedBy(5.dp)) {
            Text(label,color=p.secondary,fontSize=9.sp,letterSpacing=.4.sp,maxLines=2)
            Row(verticalAlignment=Alignment.Bottom,horizontalArrangement=Arrangement.spacedBy(5.dp)) {
                Text(value,color=p.ink,fontSize=if(value.length>8)15.sp else 22.sp,fontFamily=FontFamily.Monospace,fontWeight=FontWeight.Medium,
                    maxLines=1,overflow=TextOverflow.Ellipsis,modifier=Modifier.weight(1f,fill=false))
                Text(unit,color=p.secondary,fontSize=10.sp,modifier=Modifier.padding(bottom=3.dp))
            }
        }
    }
}

@Composable
private fun MeasurementNote(frame:CalibrationFrame,p:CalibrationPalette,chinese:Boolean) {
    val invalid=frame.expected.count {!it.visible()}+frame.actual.count {!it.visible()}
    Column(verticalArrangement=Arrangement.spacedBy(5.dp)) {
        if(frame.outcome.isNotBlank())Text(frame.outcome,color=p.ink,fontSize=12.sp,lineHeight=17.sp,
            modifier=Modifier.testTag("calibration-outcome"))
        if(invalid>0)Text(if(chinese)"$invalid 个非有限或越界坐标未绘制" else "$invalid invalid or out-of-range coordinates were not plotted",
            color=p.deviation,fontSize=10.sp)
        Text(if(chinese)"网格保持屏幕比例。轨迹按触点编号连线，偏差线比较各编号末点。" else "Screen proportions are preserved. Samples connect within each pointer ID. Offset lines compare the last samples for that ID.",
            color=p.secondary,fontSize=10.sp,lineHeight=14.sp)
    }
}

@Composable
private fun CalibrationCoordinates(frame:CalibrationFrame,p:CalibrationPalette,modifier:Modifier) {
    val density=LocalDensity.current
    val paint=remember(p.secondary,density) {Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color=p.secondary.toArgb();textSize=with(density){9.sp.toPx()};typeface=android.graphics.Typeface.MONOSPACE
    }}
    val description=if(LocalSolLanguage.current.code.startsWith("zh"))"预期 ${frame.expected.count {it.visible()}} 个触点，已接收 ${frame.actual.count {it.visible()}} 个触点"
        else "${frame.expected.count {it.visible()}} expected, ${frame.actual.count {it.visible()}} received"
    Canvas(modifier.semantics {contentDescription=description}) {
        val margin=24.dp.toPx()
        val availableW=(size.width-margin*2).coerceAtLeast(1f)
        val availableH=(size.height-margin*2).coerceAtLeast(1f)
        val ratio=if(frame.width>0 && frame.height>0)frame.width.toFloat()/frame.height else 1f
        val w=min(availableW,availableH*ratio)
        val h=w/ratio
        val origin=Offset((size.width-w)/2,(size.height-h)/2)
        fun point(m:CalibrationMark)=origin+Offset(m.x*w,m.y*h)
        drawRect(p.background,origin,Size(w,h))
        for(i in 0..10) {
            val f=i/10f
            drawLine(if(i%5==0)p.line else p.grid,origin+Offset(w*f,0f),origin+Offset(w*f,h),strokeWidth=1.dp.toPx())
            drawLine(if(i%5==0)p.line else p.grid,origin+Offset(0f,h*f),origin+Offset(w,h*f),strokeWidth=1.dp.toPx())
        }
        drawRect(p.line,origin,Size(w,h),style=Stroke(1.dp.toPx()))
        for(i in listOf(0,5,10)) {
            val label=(i*10).toString()
            drawContext.canvas.nativeCanvas.drawText(label,origin.x+w*i/10f-paint.measureText(label)/2,origin.y+h+14.dp.toPx(),paint)
            drawContext.canvas.nativeCanvas.drawText(label,origin.x-paint.measureText(label)-6.dp.toPx(),origin.y+h*i/10f+3.dp.toPx(),paint)
        }
        fun samples(marks:List<CalibrationMark>,color:Color,dashed:Boolean) {
            val path=Path()
            for(track in marks.groupBy {it.id}.values) {
                var active=false
                for(mark in track) {
                    if(!mark.visible()) {active=false;continue}
                    val pos=point(mark)
                    if(active)path.lineTo(pos.x,pos.y) else path.moveTo(pos.x,pos.y)
                    active=true
                }
            }
            drawPath(path,color.copy(alpha=.72f),style=Stroke(if(dashed)1.5.dp.toPx() else 2.dp.toPx(),
                pathEffect=if(dashed)PathEffect.dashPathEffect(floatArrayOf(5.dp.toPx(),4.dp.toPx())) else null))
        }
        samples(frame.expected,p.blue,true)
        samples(frame.actual,p.received,false)
        val expected=frame.expected.groupBy {it.id}.mapNotNull {(id,marks)->marks.lastOrNull()?.takeIf {it.visible()}?.let {id to it}}.toMap()
        frame.actual.groupBy {it.id}.values.mapNotNull {it.lastOrNull()?.takeIf {mark->mark.visible()}}.forEach {actual->expected[actual.id]?.let {target->
            drawLine(p.deviation.copy(alpha=.8f),point(target),point(actual),strokeWidth=1.dp.toPx())
        }}
        frame.expected.filter {it.visible()}.forEach {mark->
            val pos=point(mark)
            drawCircle(p.panel,5.dp.toPx(),pos)
            drawCircle(p.blue,5.dp.toPx(),pos,style=Stroke(1.5.dp.toPx()))
        }
        expected.values.forEach {mark->
            val pos=point(mark)
            val label=mark.id.toString()
            val x=pos.x+if(mark.x>.8f)-paint.measureText(label)-8.dp.toPx() else 8.dp.toPx()
            val y=pos.y+if(mark.y<.12f)15.dp.toPx() else -8.dp.toPx()
            drawContext.canvas.nativeCanvas.drawText(label,x,y,paint)
        }
        frame.actual.filter {it.visible()}.forEach {mark->
            drawCircle(p.panel,4.5.dp.toPx(),point(mark))
            drawCircle(p.received,3.dp.toPx(),point(mark))
        }
    }
}
