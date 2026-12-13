package ai.sol.next.canvas

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.os.SystemClock
import android.util.Base64
import android.widget.Toast
import ai.sol.next.SolNextApp
import ai.sol.next.os.SolOsAccessibilityService
import ai.sol.next.vision.CircleResearch
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import java.io.ByteArrayOutputStream
import java.util.UUID

/** In-process handoff only. The preview frame is never written to disk or put in an Intent. */
internal object CircleFlow {
    data class Owner(val user:String?,val thread:String)
    class Frame(val owner:Owner,val bitmap:Bitmap,val query:String,val at:Long=SystemClock.elapsedRealtime())
    private val incoming=MutableStateFlow<Frame?>(null)
    val frames:kotlinx.coroutines.flow.StateFlow<Frame?> get()=incoming
    fun owner(app:SolNextApp)=Owner(app.auth.account.value?.uid,app.conversations.activeThread().id)
    fun consume(frame:Frame)=incoming.compareAndSet(frame,null)
    fun publish(app:SolNextApp,owner:Owner,source:Bitmap,query:String):Boolean {
        if(owner!=owner(app)||source.isRecycled||minOf(source.width,source.height)<8)return false
        val frame=Frame(owner,source,CircleIntent.subject(query))
        incoming.value=frame
        app.appScope.launch {delay(30_000); consume(frame)}
        return true
    }
    fun show(app:SolNextApp):Boolean=runCatching {
        app.startActivity(Intent(app,SolCanvasActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP))
        true
    }.getOrDefault(false)
    suspend fun decode(base64:String):Bitmap?=withContext(Dispatchers.Default){
        runCatching {
            val bytes=Base64.decode(base64.substringAfter("base64,"),Base64.DEFAULT)
            val opts=BitmapFactory.Options().apply{inJustDecodeBounds=true}
            BitmapFactory.decodeByteArray(bytes,0,bytes.size,opts)
            if(opts.outWidth<=0 || opts.outHeight<=0) return@runCatching null
            opts.inJustDecodeBounds=false
            while(maxOf(opts.outWidth,opts.outHeight)/opts.inSampleSize.coerceAtLeast(1)>2400)
                opts.inSampleSize=opts.inSampleSize.coerceAtLeast(1)*2
            BitmapFactory.decodeByteArray(bytes,0,bytes.size,opts)
        }.getOrNull()
    }
    suspend fun activeScreen(app:SolNextApp,slot:String?,key:String?):Bitmap?=withContext(Dispatchers.Default) {
        if(slot!=null) {
            val pool=app.vscreenPool
            if(key==null || key!=pool.controlKey(slot))return@withContext null
            val bitmap=pool.latestSlotBitmapCopy(slot)
            return@withContext bitmap?.takeIf{key==pool.controlKey(slot)}
        }
        val display=app.dualDriver.activeVirtualDisplay() ?:return@withContext null
        display.latestFullBitmapCopy()?.takeIf {display===app.dualDriver.activeVirtualDisplay()}
    }
    suspend fun externalScreen(app:SolNextApp):Bitmap? {
        val service=SolOsAccessibilityService.instance ?: return null
        if(app.session.appInForeground.value && !app.session.backgroundForCaptureIfNeeded())return null
        try {
            val pkg=withTimeoutOrNull(1500L) {
                SolOsAccessibilityService.foregroundPkg.first {it.isNotBlank() && it!=app.packageName}
            } ?:return null
            val frame=service.captureRawBitmap()
            return frame?.takeIf{SolOsAccessibilityService.foregroundPkg.value==pkg}
        } finally {show(app)}
    }
}

private fun circleLocale(app:SolNextApp,cn:String,en:String,ru:String)=when(
    ai.sol.next.i18n.SolI18n.resolveForContext(app,app.settings.appLanguage.value).code.substringBefore('-')
) {"zh"->cn;"ru"->ru;else->en}

internal fun circleError(app:SolNextApp) {
    Toast.makeText(app,circleLocale(app,"未取得指定画面。可从相册选择图片，或在目标页面长按悬浮窗的截屏按钮。","This screen is unavailable. Select a photo, or hold Shot on the floating panel.","Экран недоступен. Выберите фото или удерживайте «Снимок» на панели."),Toast.LENGTH_LONG).show()
}

@Composable internal fun CircleHost(app:SolNextApp,thread:String,user:String?,committed:(Bitmap)->Unit,restore:(String)->Unit) {
    val incoming by CircleFlow.frames.collectAsState()
    val owner=CircleFlow.Owner(user,thread)
    var preview by remember(owner){mutableStateOf<CircleFlow.Frame?>(null)}
    var busy by remember(owner){mutableStateOf<Job?>(null)}
    var notice by remember(owner){mutableStateOf("")}
    val scope=rememberCoroutineScope()
    DisposableEffect(owner){onDispose {busy?.cancel()}}
    LaunchedEffect(incoming,owner) {
        val item=incoming ?:return@LaunchedEffect
        if(CircleFlow.consume(item) && owner==item.owner && owner==CircleFlow.owner(app) && SystemClock.elapsedRealtime()-item.at in 0L..30_000L) {
            busy?.cancel()
            busy=null;notice="";preview=item
        }
    }
    fun l(cn:String,en:String,ru:String)=circleLocale(app,cn,en,ru)
    val frame=preview
    if(frame!=null && frame.owner==owner && busy==null) {
        CircleSearchSheet(frame.bitmap,frame.query,onDismiss={
            preview=null
            if(frame.query.isNotBlank())restore(frame.query)
        }) { area,question,evidence ->
            val bounds=Rect(area)
            if(busy==null && preview===frame && owner==CircleFlow.owner(app) &&
                bounds.intersect(0,0,frame.bitmap.width,frame.bitmap.height) && bounds.width()>=8 && bounds.height()>=8) {
                val job=scope.launch(start=CoroutineStart.LAZY) {
                    try {
                        val crop=withContext(Dispatchers.Default) {
                            Bitmap.createBitmap(frame.bitmap,bounds.left,bounds.top,bounds.width(),bounds.height())
                        }
                        val canSee=app.mesh.isVisionSupported(ai.sol.next.core.net.SolMeshClient.DEFAULT_MODEL)
                        val encoded=async(Dispatchers.Default) {
                            val stream=ByteArrayOutputStream()
                            check(crop.compress(Bitmap.CompressFormat.JPEG,91,stream))
                            Base64.encodeToString(stream.toByteArray(),Base64.NO_WRAP)
                        }
                        var localOnly=false
                        var localReport=""
                        val facts=CircleResearch.inspect(app,crop,question,evidence,
                            onSummary={localReport=it},
                            onLocalOnly={localOnly=true;localReport=it})
                        val b64=encoded.await()
                        ensureActive()
                        if(frame!==preview || owner!=CircleFlow.owner(app)) return@launch
                        if(localOnly || !app.hasConfiguredModelApi()) {
                            notice=localReport.ifBlank{l("本机暂未识别出足够线索，请缩小选区或补充特征。","Select a smaller region or add detail.","Уточните область или добавьте признаки.")}
                            preview=null
                            return@launch
                        }
                        check(facts.isNotBlank())
                        val prompt=question.ifBlank {l("识别选中区域并搜索依据","Identify this area and find supporting sources","Найди сведения об объекте в выделенной области")}
                        val context=buildString {
                            append("Selected region ").append(crop.width).append(" × ").append(crop.height).append(". ")
                            append(if(canSee)"Only the approved region is attached.\n" else "Use the on-device observations below. No image is attached to the text model.\n")
                            append(facts)
                        }
                        preview=null
                        committed(frame.bitmap)
                        app.session.converse(text=prompt,attachedImageBase64=b64,attachedImageMime="image/jpeg",
                            chatOnlyMode=true,historyOverride=emptyList(),regionEvidence=context,
                            onFinished={_,err->
                                if(err!=null && owner==CircleFlow.owner(app))scope.launch {
                                    notice=l("对话服务未完成，以下为本机取得的线索","Model unavailable. Local evidence","Сервис недоступен. Локальные данные")+"\n\n"+
                                        localReport
                                }
                            })
                    } catch(cancel:CancellationException){throw cancel}
                    catch(_:Exception){ if(owner==CircleFlow.owner(app))circleError(app) }
                    finally { if(busy===coroutineContext[Job])busy=null }
                }
                busy=job;job.start()
            } else if(busy==null)circleError(app)
        }
    }
    if(busy!=null) {
        AlertDialog(onDismissRequest={busy?.cancel()},title={Text(l("正在检索选区","Looking up your selection","Поиск по выделению"))},
            text={LinearProgressIndicator(Modifier.fillMaxWidth())},
            confirmButton={TextButton({busy?.cancel()}){Text(l("取消","Cancel","Отмена"))}})
    }
    if(notice.isNotEmpty())AlertDialog(onDismissRequest={notice=""},title={Text(l("选区线索","Local evidence","Сведения"))},
        text={SelectionContainer { Text(notice,Modifier.heightIn(max=360.dp).verticalScroll(rememberScrollState())) }},
        confirmButton={TextButton({notice=""}){Text(l("完成","Done","Готово"))}})
}
