package ai.sol.next.canvas

import ai.sol.next.core.net.SolInputImage
import android.graphics.Bitmap
import android.graphics.Paint
import android.util.Base64
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import java.io.ByteArrayOutputStream
import kotlin.math.*

/** Only a rendered copy may leave this editor. No paths to the original, edit list or old OCR. */
internal suspend fun editedAttachment(bitmap:Bitmap):ComposerPhoto = withContext(Dispatchers.Default) {
    val bytes=ByteArrayOutputStream()
    check(bitmap.compress(Bitmap.CompressFormat.JPEG,92,bytes) && bytes.size()>0)
    val text=runBitmapOcr(bitmap)
    ensureActive()
    ComposerPhoto(bitmap,SolInputImage(Base64.encodeToString(bytes.toByteArray(),Base64.NO_WRAP),localText=text))
}

@Composable internal fun PhotoEditor(photo:ComposerPhoto,draft:ComposerPhotoDraft,onCancel:()->Unit,onDone:(ComposerPhoto)->Unit) {
    val language=ai.sol.next.i18n.LocalSolLanguage.current.code.substringBefore('-')
    fun label(zh:String,en:String,ru:String)=when(language){"zh"->zh;"ru"->ru;else->en}
    val modes=listOf(label("遮盖","Cover","Скрыть"),label("裁切","Crop","Обрезать"),label("箭头","Arrow","Стрелка"))
    var mode by remember(photo){mutableIntStateOf(0)}
    val edits=remember(photo){mutableStateListOf(photo.bitmap)}
    val bitmap=edits.last()
    var start by remember {mutableStateOf<Offset?>(null)}
    var end by remember {mutableStateOf<Offset?>(null)}
    var working by remember {mutableStateOf(false)}
    var error by remember {mutableStateOf(false)}
    val scope=rememberCoroutineScope()
    Column(Modifier.fillMaxWidth().padding(14.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)){
            modes.forEachIndexed { i,text-> FilterChip(selected=i==mode,onClick={mode=i},label={Text(text)},enabled=!working) }
        }
        Text(label("在图片上拖动，松手预览。仅替换这张附件。","Drag, then release to preview. Only this attachment changes.","Проведите по фото для предпросмотра. Меняется только вложение."),style=MaterialTheme.typography.bodySmall)
        Box(Modifier.fillMaxWidth().weight(1f),contentAlignment=Alignment.Center) {
            Box(Modifier.aspectRatio(bitmap.width.toFloat()/bitmap.height).testTag("photo-edit-surface")
                .pointerInput(bitmap,mode,working){
                    if(working) return@pointerInput
                    detectDragGestures(
                        onDragStart={ start=it;end=it },
                        onDragCancel={ start=null;end=null },
                        onDragEnd={
                            val a=start
                            val b=end
                            start=null;end=null
                            if(a!=null && b!=null && (a-b).getDistance()>=3f) {
                                val rect=PixelSelection.resolve(bitmap.width,bitmap.height,size.width,size.height,a.x,a.y,b.x,b.y)
                                if(rect!=null || mode==2) {
                                    val updated=if(mode==1 && rect!=null) {
                                        Bitmap.createBitmap(bitmap,rect.left,rect.top,rect.right-rect.left,rect.bottom-rect.top)
                                    } else {
                                        val copy=bitmap.copy(Bitmap.Config.ARGB_8888,true)
                                        val canvas=android.graphics.Canvas(copy)
                                        val ink=Paint().apply{color=android.graphics.Color.BLACK}
                                        if(mode==0 && rect!=null) {
                                            canvas.drawRect(rect.left.toFloat(),rect.top.toFloat(),rect.right.toFloat(),rect.bottom.toFloat(),ink)
                                        } else {
                                            val sx=bitmap.width.toFloat()/size.width
                                            val sy=bitmap.height.toFloat()/size.height
                                            val x=b.x*sx;val y=b.y*sy
                                            val angle=atan2(y-a.y*sy,x-a.x*sx)
                                            val length=min(22f*sx,(a-b).getDistance()*sx*0.42f)
                                            ink.color=android.graphics.Color.rgb(240,54,49)
                                            ink.isAntiAlias=true;ink.strokeWidth=max(2f,3.2f*sx);ink.strokeCap=Paint.Cap.ROUND
                                            canvas.drawLine(a.x*sx,a.y*sy,x,y,ink)
                                            for(theta in listOf(angle-0.55f,angle+0.55f))
                                                canvas.drawLine(x,y,x-length*cos(theta),y-length*sin(theta),ink)
                                        }
                                        copy
                                    }
                                    if(updated!==bitmap) {
                                        if(edits.size>=6) edits.removeAt(1)
                                        edits.add(updated)
                                    }
                                }
                            }
                        }
                    ){change,_-> change.consume();end=change.position }
                }){
                Image(bitmap.asImageBitmap(),null,Modifier.fillMaxSize(),contentScale=ContentScale.FillBounds)
                Canvas(Modifier.fillMaxSize()){
                    val a=start?:return@Canvas
                    val b=end?:return@Canvas
                    val origin=Offset(min(a.x,b.x),min(a.y,b.y))
                    val extent=Size(abs(a.x-b.x),abs(a.y-b.y))
                    when(mode){
                        0->drawRect(Color.Black,origin,extent)
                        1->drawRect(Color(0xFF3797FF),origin,extent,style=Stroke(2.dp.toPx()))
                        2->drawLine(Color.Red,a,b,3.dp.toPx())
                    }
                }
            }
        }
        if(working) LinearProgressIndicator(Modifier.fillMaxWidth())
        if(error) Text(label("处理未完成，原图已保留。","Could not apply edits. Original retained.","Изменения не применены. Исходник сохранён."),color=MaterialTheme.colorScheme.error)
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
            TextButton(onClick=onCancel,enabled=!working){Text(label("取消","Cancel","Отмена"))}
            TextButton(onClick={ edits.removeAt(edits.lastIndex) },enabled=edits.size>1 && !working){Text(label("撤销","Undo","Отменить"))}
            Button(onClick={
                if(!working && draft.busy==0){
                    working=true;error=false
                    scope.launch(start=CoroutineStart.UNDISPATCHED) {
                        draft.busy++
                        try {
                            val replacement=editedAttachment(bitmap)
                            if(photo in draft.images) onDone(replacement)
                        } catch(cancel:CancellationException){throw cancel}
                        catch(_:Exception){error=true}
                        finally {draft.busy--;working=false}
                    }
                }
            },enabled=edits.size>1 && !working && draft.busy==0,modifier=Modifier.testTag("apply-photo-edit")){
                Text(label("替换附件","Apply","Применить"))
            }
        }
    }
}
