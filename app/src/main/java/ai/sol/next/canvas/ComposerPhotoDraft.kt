package ai.sol.next.canvas

import ai.sol.next.core.net.SolInputImage
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import kotlinx.coroutines.sync.Mutex

internal class ComposerPhoto(val bitmap:android.graphics.Bitmap, val input:SolInputImage, val video:Boolean=false)
internal class ComposerPhotoDraft {
    var images by mutableStateOf<List<ComposerPhoto>>(emptyList())
    var fileName by mutableStateOf<String?>(null)
    var fileSize by mutableStateOf<String?>(null)
    var fileText by mutableStateOf<String?>(null)
    var text = ""
    var restoreText by mutableStateOf<String?>(null)
    var busy by mutableIntStateOf(0)
    var warning by mutableStateOf("")
    val lock=Mutex()
    fun clearAttachments() {
        images=emptyList();fileName=null;fileSize=null;fileText=null;warning=""
    }
}
internal val LocalPhotoDraft=staticCompositionLocalOf<ComposerPhotoDraft?>{null}
internal val LocalScreenAttachment=compositionLocalOf<(() -> Unit)?> {null}

@Composable internal fun ComposerPhotoStrip(draft:ComposerPhotoDraft) {
    val lang=ai.sol.next.i18n.LocalSolLanguage.current.code.substringBefore('-')
    fun l(zh:String,en:String,ru:String)=when(lang){"zh"->zh;"ru"->ru;else->en}
    val app=androidx.compose.ui.platform.LocalContext.current.applicationContext as? ai.sol.next.SolNextApp
    var preview by remember(draft){mutableStateOf<ComposerPhoto?>(null)}
    val pictures=draft.images
    pictures.forEachIndexed { i,photo ->
        val label=l("图片","Image","Изображение")+" ${i+1}/${pictures.size}"
        val image=remember(photo){photo.bitmap.asImageBitmap()}
        Box(Modifier.size(74.dp).clip(RoundedCornerShape(13.dp))) {
            Image(image,label,modifier=Modifier.fillMaxSize().clickable { preview=photo }.testTag("composer-photo-$i"),
                contentScale=ContentScale.Crop)
            Text("${i+1}",color=Color.White,fontSize=12.sp,
                modifier=Modifier.align(Alignment.BottomStart).background(Color(0xC0121F38)).padding(horizontal=7.dp,vertical=2.dp))
            IconButton(enabled=draft.busy==0,onClick={draft.images=draft.images.filterNot {it===photo};draft.warning=""},
                modifier=Modifier.align(Alignment.TopEnd).size(34.dp).background(Color(0xBF12203A),RoundedCornerShape(10.dp))
                    .testTag("composer-photo-remove-$i")) {
                Text("×",color=Color.White,fontSize=21.sp)
            }
        }
    }
    preview?.takeIf {it in pictures}?.let { photo->
        val index=pictures.indexOf(photo)
        var editing by remember(photo){mutableStateOf(false)}
        Dialog(onDismissRequest={if(draft.busy==0){if(editing) editing=false else preview=null}}) {
            Surface(shape=RoundedCornerShape(18.dp)) {
                if(editing) PhotoEditor(photo,draft,onCancel={editing=false}) { edited->
                    draft.images=draft.images.map { if(it===photo) edited else it }
                    preview=edited
                } else Column(Modifier.fillMaxWidth().padding(14.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                    Text(l("图片","Image","Изображение")+" ${index+1}/${pictures.size}")
                    Image(photo.bitmap.asImageBitmap(),null,modifier=Modifier.fillMaxWidth().weight(1f,fill=false),contentScale=ContentScale.Fit)
                    if (!photo.video) Text(if(photo.input.localText.isBlank())
                        l("本机未识别到清晰文字","No readable text detected locally","Текст не распознан на устройстве")
                        else l("已在本机提取文字","Text extracted locally","Текст распознан на устройстве"),
                        style=MaterialTheme.typography.bodySmall)
                    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
                        if(!photo.video && app!=null) TextButton({
                            if(CircleFlow.publish(app,CircleFlow.owner(app),photo.bitmap,draft.text))preview=null
                        },enabled=draft.busy==0){Text(l("圈搜","Circle search","Поиск"))}
                        if(!photo.video) TextButton({editing=true},enabled=draft.busy==0,modifier=Modifier.testTag("photo-edit")){Text(l("编辑","Edit","Правка"))}
                        TextButton({ preview=pictures[index-1] },enabled=index>0){Text("‹",fontSize=22.sp)}
                        TextButton({ preview=pictures[index+1] },enabled=index<pictures.lastIndex){Text("›",fontSize=22.sp)}
                        TextButton({ draft.images=draft.images.filterNot {it===photo};preview=null },enabled=draft.busy==0){
                            Text(l("移除","Remove","Удалить"))
                        }
                        TextButton({preview=null}){Text(l("完成","Done","Готово"))}
                    }
                }
            }
        }
    }
}
