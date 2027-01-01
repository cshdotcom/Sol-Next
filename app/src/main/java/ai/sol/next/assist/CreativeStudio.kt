package ai.sol.next.assist

import ai.sol.next.auth.activeManagedMedia
import ai.sol.next.canvas.orbit.*
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import java.io.File
import kotlin.math.*

@Composable internal fun CreativeStudio(t:CreativeSession,wallpaper:Boolean,navigate:(String)->Unit) {
    var prompt by remember {mutableStateOf("")}
    var mode by remember {mutableIntStateOf(0)}
    var preview by remember {mutableStateOf<Bitmap?>(null)}
    var confirm by remember {mutableStateOf<String?>(null)}
    var ratio by remember {mutableIntStateOf(0)}
    LaunchedEffect(Unit) {
        if(t.current())AssistBridge.take()?.let {prompt=it.take(6000)}
    }
    if(!wallpaper) {
        WorkActions {
            listOf(t("描述生成","Text to image","По описанию"),t("草图转绘","Sketch to art","По наброску")).forEachIndexed {i,title->
                FilterChip(selected=mode==i,onClick={mode=i;t.clear()},enabled=!t.busy,label={Text(title)})
            }
        }
    }
    if(mode==1 && !wallpaper){CreativeSketch(t);return}
    val examples=if(wallpaper)listOf(
        t("蓝色海岸与晨雾","Blue coast in morning mist","Синий берег в тумане"),
        t("森林山谷","Forest valley","Лесная долина"),
        t("粉色日落","Pink sunset","Розовый закат"),
        t("星夜与山峦","Starry mountain night","Звёздная ночь в горах"))
    else listOf(t("书店海报，版画风格","Bookshop poster in linocut","Книжный плакат, линогравюра"),
        t("植物手帐，水彩插画","Watercolor botanical journal","Акварельный гербарий"))
    WorkPanel(toned=true) {
        OutlinedTextField(prompt,{prompt=it.take(6000)},label={Text(t("画面描述","Image description","Описание изображения"))},
            modifier=Modifier.fillMaxWidth().testTag("creative-prompt"),minLines=2,maxLines=6,enabled=!t.busy)
        Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(7.dp)) {
            examples.forEach {s->SuggestionChip(onClick={prompt=s},label={Text(s)},enabled=!t.busy)}
        }
        if(!wallpaper)WorkActions {
            listOf("1:1","9:16","16:9").forEachIndexed {i,name->
                FilterChip(selected=ratio==i,onClick={ratio=i},label={Text(name)},enabled=!t.busy)
            }
        }
    }
    if(wallpaper) {
        Text(t("本机绘制山景，用颜色关键词选色，以描述生成不同的山形、光线和星空。要自由描绘其他主题，可用模型。",
            "Local landscapes use color keywords and your text to vary the hills, light and sky. Use a model for other subjects.",
            "Пейзаж создаётся на устройстве. Цвет, холмы и небо зависят от текста. Для других сюжетов используйте модель."),
            style=MaterialTheme.typography.bodySmall)
        Button(enabled=!t.busy && prompt.isNotBlank(),modifier=Modifier.fillMaxWidth().testTag("creative-local-wallpaper"),onClick={
            val text=prompt.trim()
            val metrics=t.app.resources.displayMetrics
            val aspect=min(metrics.widthPixels,metrics.heightPixels).toFloat()/max(metrics.widthPixels,metrics.heightPixels).coerceAtLeast(1)
            t.run {
                val result=withContext(Dispatchers.Default){CreativeArt.wallpaper(text,aspect)}
                t.ready();preview=result
            }
        }){Text(t("本机生成山景","Create local landscape","Создать пейзаж"))}
    }
    WorkActions {
        Button(enabled=!t.busy && prompt.isNotBlank(),modifier=Modifier.testTag("creative-model-image"),onClick={
            val profile=t.app.ccSwitch.activeImageProfile()
            if(profile==null && t.app.activeManagedMedia("image")==null)t.notice=t("请先配置生图模型。","Configure an image model first.","Настройте модель изображений.")
            else confirm=prompt.trim()
        }) {Text(t("用模型生成","Generate with model","Создать с моделью"))}
        OutlinedButton(enabled=!t.busy,onClick={navigate("media")}){Text(t("生图设置","Image settings","Настройки модели"))}
        TextButton(enabled=!t.busy && prompt.isNotBlank(),onClick={
            if(t.current()){AssistBridge.put(prompt.trim());navigate("chat")}
        }){Text(t("带到对话","Chat draft","В черновик"))}
    }
    confirm?.let { text->
        val managed=t.app.activeManagedMedia("image")
        AlertDialog(onDismissRequest={confirm=null},title={Text(t("生成图片？","Generate image?","Создать изображение?"))},
            text={Text(if(managed!=null) t(
                "${managed.model.displayName} · $${managed.model.priceUsd} / 张。图片会存入成果中心，并尝试同步到系统相册。",
                "${managed.model.displayName} · $${managed.model.priceUsd} per image. Saved to Results, with a Gallery copy if available.",
                "${managed.model.displayName} · $${managed.model.priceUsd} за изображение. Результат сохранится в приложении, также возможна копия в галерее.")
                else t("描述将发给当前生图服务，可能计费。生成结果会存入成果中心，并尝试同步到系统相册。",
                "Your description goes to the selected image service and may incur charges. Sol saves the result in Results and attempts a Gallery copy.",
                "Описание получит выбранный сервис. Возможна плата. Результат сохранится в приложении, также возможна копия в галерее."))},
            dismissButton={TextButton(onClick={confirm=null}){Text(t("取消","Cancel","Отмена"))}},
            confirmButton={Button(onClick={
                confirm=null;preview=null
                if(managed?.isCurrent(t.app)==false || (managed==null && t.app.activeManagedMedia("image")!=null)) {
                    t.notice=t("生图配置已变化，请重新确认。","Image settings changed. Review again.","Настройки изменились. Подтвердите ещё раз.")
                    return@Button
                }
                val hint=if(wallpaper)"9:16" else listOf("1:1","9:16","16:9")[ratio]
                t.run(t("未获得可解码的图片，请核对生图设置和服务状态。","No readable image returned. Check model settings and service availability.",
                    "Не получено читаемое изображение. Проверьте модель и доступность сервиса.")) {
                    t.notice=t("等待生图服务…","Waiting for the image service…","Ожидание сервиса…")
                    val request=if(wallpaper)text+"\n"+t("竖屏手机壁纸，顶部留白，不加图标和文字。",
                        "Portrait phone wallpaper, quiet space at the top, no icons or text.",
                        "Вертикальные обои, свободное место сверху, без значков и надписей.") else text
                    val response=t.app.mediaGen.generateImage(prompt=request,aspectRatioHint=hint)
                    val entry=checkNotNull(response.file)
                    check(response.ok && entry.sizeBytes>0)
                    val image=withContext(Dispatchers.IO){creativeDecode(ImageDecoder.createSource(File(entry.filePath)))}
                    t.ready();preview=image;t.saved(entry)
                }
            }){Text(t("确认生成","Generate","Создать"))}})
    }
    preview?.let {image->
        WorkSection(t("作品预览","Preview","Предпросмотр"))
        CreativePreview(image,t("作品","Artwork","Изображение"),wallpaper)
        WorkActions {
            if(t.result==null)Button(enabled=!t.busy,onClick={t.run {
                t.saved(t.saveBitmap(image,"Landscape",t("本机生成山景","Local landscape","Пейзаж на устройстве")))
            }}){Text(t("保存副本","Save copy","Сохранить копию"))}
            if(wallpaper)OutlinedButton(enabled=!t.busy,onClick={
                val entry=t.result
                if(entry!=null)t.wallpaper(entry)
                else t.run {
                    val saved=t.saveBitmap(image,"Landscape",t("本机生成山景","Local landscape","Пейзаж на устройстве"))
                    t.saved(saved);t.wallpaper(saved)
                }
            }){Text(t("系统壁纸预览","System wallpaper preview","Предпросмотр обоев"))}
        }
    }
}

@Composable private fun CreativeSketch(t:CreativeSession) {
    var lines by remember {mutableStateOf<List<SketchLine>>(emptyList())}
    val live=remember {mutableStateListOf<Pair<Float,Float>>()}
    var color by remember {mutableIntStateOf(0xff263f8d.toInt())}
    var brush by remember {mutableFloatStateOf(14f)}
    var style by remember {mutableIntStateOf(0)}
    var art by remember {mutableStateOf<Bitmap?>(null)}
    fun invalidate(){art=null;t.clear()}
    Text(t("在纸上画几笔，选画风后本机转绘。草图不会发送给模型。",
        "Draw on the paper and choose a local style. Your sketch stays on this device.",
        "Нарисуйте эскиз и выберите стиль. Эскиз обрабатывается на устройстве."),style=MaterialTheme.typography.bodyMedium)
    Canvas(Modifier.fillMaxWidth().aspectRatio(4f/3f).clip(RoundedCornerShape(20.dp)).background(Color(0xFFFFFCF3))
        .border(1.dp,MaterialTheme.colorScheme.outlineVariant,RoundedCornerShape(20.dp))
        .testTag("creative-sketch").pointerInput(color,brush,t.busy){
            if(t.busy)return@pointerInput
            awaitEachGesture {
                val start=awaitFirstDown();start.consume()
                if(lines.size>=75){t.notice=t("画笔已满，请撤销或清空。","Stroke limit reached. Undo or clear.","Лимит штрихов. Отмените или очистите.");return@awaitEachGesture}
                invalidate()
                fun point(p:Offset) {
                    if(live.size<1500)live+=(p.x/size.width).coerceIn(0f,1f) to (p.y/size.height).coerceIn(0f,1f)
                }
                live.clear();point(start.position)
                try {
                    while(true) {
                        val event=awaitPointerEvent()
                        val change=event.changes.singleOrNull {it.id==start.id} ?: break
                        if(change.isConsumed)break
                        point(change.position);change.consume()
                        if(!change.pressed){lines=lines+SketchLine(live.toList(),color,brush);break}
                    }
                } finally {live.clear()}
            }
        }) {
        fun draw(points:List<Pair<Float,Float>>,ink:Int,width:Float) {
            var prev:Offset?=null
            for((x,y) in points) {
                val next=Offset(x*size.width,y*size.height)
                if(prev==null)drawCircle(Color(ink),width*size.width/2400,next)
                else drawLine(Color(ink),prev,next,width*size.width/1200,StrokeCap.Round)
                prev=next
            }
        }
        lines.forEach {draw(it.points,it.color,it.brush)}
        draw(live,color,brush)
    }
    WorkActions {
        val palette=listOf(0xff263f8d,0xff171e30,0xffcd5365,0xffdc883b,0xff248075,0xff8b61b5)
        val names=listOf(t("蓝","Blue","Синий"),t("墨","Ink","Чёрный"),t("红","Red","Красный"),t("橙","Orange","Оранжевый"),
            t("绿","Green","Зелёный"),t("紫","Purple","Фиолетовый"))
        palette.forEachIndexed {i,ink->
            Box(Modifier.size(42.dp).clip(CircleShape).semantics {contentDescription=names[i]}
                .clickable(enabled=!t.busy){color=ink.toInt()}.padding(4.dp).background(Color(ink),CircleShape),
                contentAlignment=Alignment.Center){
                if(color==ink.toInt())OrbitIcon(OrbitIconKind.CHECK,Color.White,18.dp)
            }
        }
    }
    Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)) {
        Slider(brush,{brush=it},modifier=Modifier.weight(1f),valueRange=5f..48f,enabled=!t.busy)
        TextButton({lines=lines.dropLast(1);invalidate()},enabled=lines.isNotEmpty() && !t.busy){Text(t("撤销","Undo","Отменить"))}
        TextButton({lines=emptyList();invalidate()},enabled=lines.isNotEmpty() && !t.busy){Text(t("清空","Clear","Очистить"))}
    }
    val names=listOf(t("水彩","Watercolor","Акварель"),t("霓虹","Neon","Неон"),t("油画","Oil paint","Масло"))
    WorkActions {
        names.forEachIndexed {i,title->FilterChip(style==i,{style=i;invalidate()},{Text(title)},enabled=!t.busy)}
    }
    Button(enabled=lines.isNotEmpty() && !t.busy,modifier=Modifier.fillMaxWidth(),onClick={
        val strokes=lines;val mode=style
        t.run {
            val image=withContext(Dispatchers.Default){CreativeArt.sketch(strokes,mode)}
            t.ready();art=image
        }
    }){Text(t("转绘草图","Render sketch","Преобразовать эскиз"))}
    art?.let {image->
        CreativePreview(image,names[style])
        OutlinedButton(enabled=!t.busy && t.result==null,onClick={t.run {t.saved(t.saveBitmap(image,"Sketch",names[style]))}}) {
            Text(t("保存到成果中心","Save to Results","Сохранить в результаты"))
        }
    }
}
