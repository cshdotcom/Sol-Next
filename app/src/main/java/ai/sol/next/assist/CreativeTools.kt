package ai.sol.next.assist

import ai.sol.next.SolNextApp
import ai.sol.next.canvas.orbit.*
import ai.sol.next.i18n.LocalSolLanguage
import ai.sol.next.superapp.SolFileAssistantManager.SolFileEntry
import android.app.WallpaperManager
import android.content.ClipData
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.*

internal class CreativeSession(val app:SolNextApp,val scope:CoroutineScope,val lang:String,val current:()->Boolean) {
    operator fun invoke(z:String,e:String,r:String)=when(lang){"zh"->z;"ru"->r;else->e}
    var notice by mutableStateOf("")
    var result by mutableStateOf<SolFileEntry?>(null)
    var job by mutableStateOf<Job?>(null)
    val busy get()=job!=null
    fun clear(){notice="";result=null}
    fun ready(){if(!current())throw CancellationException("Session changed")}
    fun run(failure:String=invoke("处理未完成，请检查文件与可用空间。","Could not finish. Check the file and storage.",
        "Не удалось завершить. Проверьте файл и свободное место."),block:suspend ()->Unit) {
        if(busy || !current())return
        clear()
        val task=scope.launch(start=CoroutineStart.LAZY) {
            try {ready();block()}
            catch(c:CancellationException){throw c}
            catch(_:Exception){if(current())notice=failure}
            catch(_:OutOfMemoryError){notice=invoke("内存不足，请选择较小文件。","Not enough memory. Choose a smaller file.","Недостаточно памяти. Выберите меньший файл.")}
            finally {job=null}
        }
        job=task
        task.start()
    }
    fun saved(file:SolFileEntry) {
        ready();result=file
        notice=invoke("已存到成果中心","Saved in Results","Сохранено в результатах")+" · "+file.name
    }
    suspend fun saveBitmap(bitmap:Bitmap,prefix:String,caption:String):SolFileEntry=withContext(Dispatchers.IO) {
        val data=ByteArrayOutputStream()
        check(bitmap.compress(Bitmap.CompressFormat.PNG,100,data) && data.size()>0)
        ensureActive();ready()
        val entry=app.fileAssistant.saveBytes("images",prefix,"png",data.toByteArray(),"image/png",caption,false)
        check(File(entry.filePath).length()==data.size().toLong())
        entry
    }
    fun wallpaper(entry:SolFileEntry) {
        if(!current())return
        try {
            val uri=app.fileAssistant.contentUriFor(File(entry.filePath))
            val intent=WallpaperManager.getInstance(app).getCropAndSetWallpaperIntent(uri)
            intent.clipData=ClipData.newUri(app.contentResolver,"Wallpaper",uri)
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            app.startActivity(intent)
            notice=invoke("已打开系统预览，请在系统界面确认。","Confirm the wallpaper in the system preview.","Подтвердите обои в системном окне.")
        } catch(_:Exception) {
            notice=invoke("系统预览不可用。可打开副本，用相册设置壁纸。","No system preview. Open the copy and set it from Gallery.",
                "Предпросмотр недоступен. Откройте копию и задайте обои из галереи.")
        }
    }
}

internal fun creativeDecode(source:ImageDecoder.Source):Bitmap {
    return ImageDecoder.decodeBitmap(source){decoder,info,_->
        val w=info.size.width;val h=info.size.height
        require(w>1 && h>1 && w.toLong()*h<=150_000_000L)
        val scale=minOf(1.0,1600.0/max(w,h),sqrt(1_800_000.0/(w.toLong()*h)))
        decoder.allocator=ImageDecoder.ALLOCATOR_SOFTWARE
        decoder.setTargetSize((w*scale).roundToInt().coerceAtLeast(2),(h*scale).roundToInt().coerceAtLeast(2))
    }
}

internal fun pickedBitmap(app:SolNextApp,uri:Uri):Bitmap {
    require(uri.scheme=="content")
    return creativeDecode(ImageDecoder.createSource(app.contentResolver,uri))
}

@Composable internal fun CreativePreview(bitmap:Bitmap,description:String,portrait:Boolean=false) {
    Box(Modifier.fillMaxWidth().heightIn(max=if(portrait)410.dp else 330.dp),contentAlignment=Alignment.Center) {
        Image(remember(bitmap){bitmap.asImageBitmap()},description,Modifier.aspectRatio(bitmap.width.toFloat()/bitmap.height)
            .clip(RoundedCornerShape(18.dp)),contentScale=ContentScale.Fit)
    }
}

@Composable internal fun CreativeTools(app:SolNextApp,tool:String,navigate:(String)->Unit) {
    val account by app.auth.account.collectAsState()
    val thread by app.conversations.activeThreadId.collectAsState()
    val lang=LocalSolLanguage.current.code.substringBefore('-')
    key(tool,account?.uid,thread,lang) {
        val scope=rememberCoroutineScope()
        val user=account?.uid
        val chat=thread
        val t=remember {CreativeSession(app,scope,lang) {
            scope.isActive && user==app.auth.account.value?.uid && chat==app.conversations.activeThreadId.value
        }}
        val scroll=rememberScrollState()
        Column(Modifier.fillMaxSize().padding(horizontal=16.dp).testTag("assist-$tool"),
            verticalArrangement=Arrangement.spacedBy(8.dp)) {
            if(t.busy)Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                LinearProgressIndicator(Modifier.weight(1f))
                TextButton(onClick={t.job?.cancel();t.notice=t("已取消等待，请核对成果中心。","Stopped waiting. Check Results.","Ожидание отменено. Проверьте результаты.")}){
                    Text(t("取消","Cancel","Отмена"))
                }
            }
            if(t.notice.isNotEmpty())Row(verticalAlignment=Alignment.CenterVertically) {
                Text(t.notice,Modifier.weight(1f),style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.primary)
                t.result?.let {file->
                    TextButton({if(t.current())app.fileAssistant.openEntryExternally(file.id)}){Text(t("打开","Open","Открыть"))}
                    TextButton({if(t.current())app.fileAssistant.shareEntry(file.id)}){Text(t("分享","Share","Поделиться"))}
                }
            }
            Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(scroll).padding(bottom=24.dp),
                verticalArrangement=Arrangement.spacedBy(12.dp)) {
                when(tool) {
                    "photo"->CreativePhoto(t)
                    "creative","wallpaper"->CreativeStudio(t,tool=="wallpaper",navigate)
                    "clean"->CreativeClean(t)
                }
            }
        }
    }
}
