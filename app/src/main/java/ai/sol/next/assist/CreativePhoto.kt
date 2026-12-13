package ai.sol.next.assist

import ai.sol.next.canvas.PixelSelection
import ai.sol.next.canvas.orbit.*
import ai.sol.next.vision.SolOnDeviceVisionCortex
import android.graphics.Bitmap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.*
import kotlinx.coroutines.*
import kotlin.math.*

@Composable internal fun CreativePhoto(t:CreativeSession) {
    var original by remember {mutableStateOf<Bitmap?>(null)}
    var revisions by remember {mutableStateOf<List<Bitmap>>(emptyList())}
    var box by remember {mutableStateOf<PixelSelection?>(null)}
    var target by remember {mutableStateOf<Pair<Int,Int>?>(null)}
    var moving by remember {mutableStateOf(false)}
    var subject by remember {mutableStateOf(true)}
    var before by remember {mutableStateOf(false)}
    fun reset() {box=null;target=null;moving=false;before=false}
    val picker=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) {uri->
        if(uri!=null && !t.busy)t.run {
            val bitmap=withContext(Dispatchers.IO){pickedBitmap(t.app,uri)}
            t.ready();original=bitmap;revisions=emptyList();reset()
        }
    }
    val bitmap=revisions.lastOrNull() ?: original
    WorkPanel(toned=true) {
        Text(t("框住主体并留一点背景。可在本机移位、擦除，或给人物和宠物照片换画风。",
            "Select a subject with a little background. Move or erase it, or restyle a portrait or pet locally.",
            "Выделите объект с небольшим запасом фона. Переместите, сотрите или стилизуйте фото человека или питомца на устройстве."))
        WorkActions {
            Button(onClick={picker.launch(arrayOf("image/*"))},enabled=!t.busy,modifier=Modifier.testTag("creative-pick-photo")) {
                Text(t("选择相片","Choose photo","Выбрать фото"))
            }
            if(revisions.isNotEmpty())OutlinedButton(onClick={before=!before},enabled=!t.busy) {
                Text(if(before)t("看修改","Edits","Изменения") else t("看原图","Original","Исходник"))
            }
        }
        Text(t("处理副本最长边 1600 像素，保留原图。","Copy up to 1600 px per side. Original kept.","Копия до 1600 пикселей. Оригинал сохраняется."),
            style=MaterialTheme.typography.bodySmall)
    }
    if(bitmap==null)return
    val w=bitmap.width;val h=bitmap.height
    val selection=box
    val destination=target
    fun transform(mode:String) {
        t.run(t("未能分离主体或补全背景。请留出背景，或改用整框。","Cannot isolate or fill. Leave a margin or use the whole box.",
            "Не удалось отделить объект. Оставьте поля или выберите всю рамку.")) {
            val output=withContext(Dispatchers.Default) {
                val pixels=IntArray(w*h)
                bitmap.getPixels(pixels,0,w,0,0,w,h)
                val result=when(mode) {
                    "cartoon"->CreativePixels.cartoon(pixels,w,h)
                    "oil"->CreativePixels.oil(pixels,w,h)
                    else->CreativePixels.edit(pixels,w,h,checkNotNull(selection),subject,if(mode=="move")checkNotNull(destination) else null)
                }
                ensureActive()
                Bitmap.createBitmap(result,w,h,Bitmap.Config.ARGB_8888)
            }
            t.ready();revisions=(revisions+output).takeLast(5);reset()
        }
    }
    Box(Modifier.fillMaxWidth().heightIn(max=370.dp).background(MaterialTheme.colorScheme.surfaceVariant,RoundedCornerShape(18.dp)),
        contentAlignment=Alignment.Center) {
        val frame=if(before)original ?: bitmap else bitmap
        val image=remember(frame){frame.asImageBitmap()}
        val latest by rememberUpdatedState(selection)
        Box(Modifier.aspectRatio(w.toFloat()/h).clip(RoundedCornerShape(12.dp))
            .testTag("creative-photo-surface").pointerInput(bitmap,moving,t.busy,before) {
                if(before || t.busy)return@pointerInput
                awaitEachGesture {
                    val down=awaitFirstDown()
                    down.consume()
                    val start=down.position
                    val b=latest
                    val bw=if(b==null)0 else b.right-b.left
                    val bh=if(b==null)0 else b.bottom-b.top
                    fun update(p:Offset) {
                        if(moving && b!=null) {
                            val x=(p.x*w/size.width-bw*.5f).roundToInt().coerceIn(0,w-bw)
                            val y=(p.y*h/size.height-bh*.5f).roundToInt().coerceIn(0,h-bh)
                            target=x to y
                        } else {
                            box=PixelSelection.resolve(w,h,size.width,size.height,start.x,start.y,p.x,p.y)
                                ?.takeIf {it.right-it.left>=4 && it.bottom-it.top>=4}
                            target=null
                        }
                    }
                    update(start)
                    while(true) {
                        val ev=awaitPointerEvent()
                        val change=ev.changes.firstOrNull {it.id==down.id} ?: break
                        if(change.isConsumed || ev.changes.size>1)break
                        change.consume();update(change.position)
                        if(!change.pressed)break
                    }
                }
            }) {
            Image(image,null,Modifier.fillMaxSize(),contentScale=ContentScale.FillBounds)
            if(!before && selection!=null)Canvas(Modifier.fillMaxSize()) {
                val sx=size.width/w;val sy=size.height/h
                val bw=selection.right-selection.left;val bh=selection.bottom-selection.top
                val origin=Offset(selection.left*sx,selection.top*sy)
                val extent=Size(bw*sx,bh*sy)
                drawRect(Color(0x331342DD),origin,extent)
                drawRect(Color(0xFF1844C4),origin,extent,style=Stroke(4.dp.toPx()))
                drawRect(Color.White,origin,extent,style=Stroke(1.7.dp.toPx()))
                if(destination!=null && moving) {
                    val dest=Offset(destination.first*sx,destination.second*sy)
                    drawImage(image,IntOffset(selection.left,selection.top),IntSize(bw,bh),
                        IntOffset(dest.x.roundToInt(),dest.y.roundToInt()),IntSize(max(1,extent.width.roundToInt()),max(1,extent.height.roundToInt())),alpha=.8f)
                    drawRect(Color(0xFFFFD169),dest,extent,style=Stroke(3.dp.toPx()))
                }
            }
        }
    }
    if(before)return
    WorkActions {
        FilterChip(!moving,{moving=false;target=null},{Text(t("框选","Select","Рамка"))},enabled=!t.busy)
        FilterChip(moving,{moving=true},{Text(t("移动","Move","Сдвиг"))},enabled=!t.busy && selection!=null)
        TextButton(enabled=!t.busy,onClick={t.run {
            val report=SolOnDeviceVisionCortex.analyzeForSubjectCrop(bitmap)
            val obj=report.objects.maxByOrNull {(it.bottom-it.top)*(it.right-it.left)}
            val raw=if(obj!=null)intArrayOf(obj.left,obj.top,obj.right,obj.bottom) else report.faces.firstOrNull()?.portraitBox
            t.ready()
            if(raw!=null && raw.size==4) {
                reset()
                box=PixelSelection.resolve(w,h,999,999,raw[0]-26f,raw[1]-26f,raw[2]+26f,raw[3]+26f)
            }
            if(raw==null || box==null)t.notice=t("请手动框选主体。","Select the subject manually.","Выделите объект вручную.")
        }}) {Text(t("定位主体","Detect subject","Найти объект"))}
    }
    if(selection!=null)WorkPanel {
        if(moving)Text(t("点按或拖动到新位置，黄框是位置预览。","Tap or drag to position the yellow preview.","Коснитесь или перетащите жёлтую рамку."))
        Row(verticalAlignment=Alignment.CenterVertically) {
            Checkbox(subject,{subject=it},enabled=!t.busy)
            Text(t("按边缘分离主体，取消则使用整框","Isolate edges. Uncheck for the entire box.","Отделить объект. Снимите флажок для всей рамки."))
        }
        Text(t("以周围像素补全，复杂背景可能留痕。","Local fill may leave seams on complex backgrounds.",
            "Заполнение соседними пикселями может оставить следы."),style=MaterialTheme.typography.bodySmall)
        WorkActions {
            if(moving)Button({transform("move")},enabled=!t.busy && destination!=null && destination!=(selection.left to selection.top)){
                Text(t("应用移动","Apply move","Переместить"))
            } else Button({transform("erase")},enabled=!t.busy){Text(t("擦除选区","Erase selection","Стереть"))}
            TextButton({reset()},enabled=!t.busy){Text(t("取消选区","Deselect","Снять выделение"))}
        }
    }
    WorkSection(t("整张相片的画风","Whole-photo styles","Стили для всего фото"))
    WorkActions {
        OutlinedButton({transform("cartoon")},enabled=!t.busy){Text(t("卡通","Cartoon","Комикс"))}
        OutlinedButton({transform("oil")},enabled=!t.busy){Text(t("油画","Oil paint","Масло"))}
        TextButton({revisions=revisions.dropLast(1);reset();t.clear()},enabled=!t.busy && revisions.isNotEmpty()){Text(t("撤销","Undo","Отменить"))}
    }
    Button(onClick={t.run {t.saved(t.saveBitmap(bitmap,"Retouch",t("本机相片处理","Local photo edit","Обработка фото")))}},
        enabled=!t.busy && revisions.isNotEmpty() && !moving,modifier=Modifier.fillMaxWidth()) {
        Text(t("保存修改副本","Save edited copy","Сохранить копию"))
    }
}
