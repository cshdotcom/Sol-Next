package ai.sol.next.superapp

import ai.sol.next.SolNextApp
import ai.sol.next.canvas.orbit.*
import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.compose.foundation.Image
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import java.io.File

private data class ResultPdfPage(val bitmap:Bitmap,val count:Int,val text:String)
private fun renderResultPage(file:File,page:Int):ResultPdfPage {
    ParcelFileDescriptor.open(file,ParcelFileDescriptor.MODE_READ_ONLY).use {fd->
        PdfRenderer(fd).use {doc->
            require(page in 0 until doc.pageCount)
            return doc.openPage(page).use {p->
                val scale=1600f/maxOf(p.width,p.height).coerceAtLeast(1)
                val bmp=Bitmap.createBitmap((p.width*scale).toInt().coerceAtLeast(1),
                    (p.height*scale).toInt().coerceAtLeast(1),Bitmap.Config.ARGB_8888)
                bmp.eraseColor(android.graphics.Color.WHITE)
                p.render(bmp,null,null,PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                val text=if(Build.VERSION.SDK_INT>=35)runCatching {
                    p.textContents.asSequence().map {it.text}.joinToString("\n").take(120000)
                }.getOrDefault("") else ""
                ResultPdfPage(bmp,doc.pageCount,text)
            }
        }
    }
}

@Suppress("DEPRECATION")
@Composable internal fun ResultOfficeSheet(
    app:SolNextApp,entry:SolFileAssistantManager.SolFileEntry,lang:String,current:()->Boolean,close:()->Unit,
) {
    fun tr(z:String,e:String,r:String)=diffLabel(lang,z,e,r)
    val manager=app.fileAssistant
    val file=remember(entry){File(entry.filePath)}
    val ext=entry.name.substringAfterLast('.').lowercase()
    val scope=rememberCoroutineScope()
    val clipboard=LocalClipboardManager.current
    var page by remember(entry.id){mutableIntStateOf(0)}
    var digest by remember(entry.id){mutableStateOf("")}
    var content by remember(page){mutableStateOf<ResultOfficeReader.Content?>(null)}
    var pdf by remember(page){mutableStateOf<ResultPdfPage?>(null)}
    var text by remember(page){mutableStateOf("")}
    var note by remember(page){mutableStateOf("")}
    var busy by remember(page){mutableStateOf(true)}
    var recognized by remember(page){mutableStateOf(false)}
    var exported by remember(page){mutableStateOf(false)}
    fun checkFile() {
        check(current() && manager.files.value.singleOrNull {it.id==entry.id}==entry)
        check(file.canonicalPath.startsWith(File(app.filesDir,"sol_files").canonicalPath+File.separator))
        check(file.isFile && file.length()==entry.sizeBytes && entry.sizeBytes in 1..20L*1024*1024)
    }
    val error=tr("读取失败。请检查格式、密码和大小，文件上限 20 MiB。","Cannot read this file. Check format, password and the 20 MiB limit.",
        "Проверьте формат, пароль и размер файла. Предел — 20 МиБ.")
    LaunchedEffect(page,entry.id) {
        try {
            withContext(ai.sol.next.os.SolWorkQueues.documentIo) {
                checkFile()
                val hash=manager.resultHistory.hash(file)
                check(digest.isBlank() || digest==hash)
                val doc=if(ext=="pdf")null else ResultOfficeReader.read(file,ext=="docx",page)
                val rendered=if(ext=="pdf")renderResultPage(file,page) else null
                checkFile();check(manager.resultHistory.hash(file)==hash)
                val body=when {
                    rendered!=null->rendered.text
                    ext=="xlsx"->if(doc!!.grid.isEmpty())"" else ResultOfficeReader.csv(doc.grid)
                    else->doc!!.paragraphs.joinToString("\n\n")
                }
                withContext(Dispatchers.Main) {
                    check(current());digest=hash;content=doc;pdf=rendered;text=body
                }
            }
        } catch(c:CancellationException){throw c}
        catch(_:Exception){note=error}
        finally{busy=false}
    }
    val data=content
    val image=pdf
    val sheet=data?.sheets?.getOrNull(page)
    val origin=when {
        sheet!=null->sheet.name+" · "+sheet.path
        ext=="pdf"->tr("第","Page","Страница")+" ${page+1} / ${image?.count ?: "…"}"+if(recognized)" · OCR" else ""
        else->"word/document.xml"
    }
    val limited=data?.limited==true || (image!=null && text.length>=120000)
    OrbitWorkSheet(close) {
        Column(Modifier.fillMaxWidth().fillMaxHeight(.94f).padding(horizontal=18.dp),
            verticalArrangement=Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment=Alignment.CenterVertically) {
                WorkHeading(ext.uppercase(),OrbitIconKind.FILE,Modifier.weight(1f))
                TextButton(onClick=close){Text(tr("返回","Back","Назад"))}
            }
            Text(entry.name+" · "+origin,style=MaterialTheme.typography.bodySmall,maxLines=3)
            if(busy)LinearProgressIndicator(Modifier.fillMaxWidth())
            if(note.isNotBlank())Text(note,style=MaterialTheme.typography.bodySmall)
            if(data!=null && data.sheets.size>1 && !busy)
                WorkTabs(data.sheets.map{it.name},page){page=it}
            if(image!=null)WorkActions {
                OutlinedButton(enabled=!busy && page>0,onClick={page--}){Text(tr("上一页","Previous","Назад"))}
                OutlinedButton(enabled=!busy && page+1<image.count,onClick={page++}){Text(tr("下一页","Next","Далее"))}
                if(text.isBlank())Button(enabled=!busy,onClick={
                    busy=true
                    scope.launch {
                        try {
                            val ocr=withContext(ai.sol.next.os.SolWorkQueues.documentIo) {
                                checkFile()
                                withTimeoutOrNull(45000L) {
                                    ai.sol.next.vision.SolVisionEngine.analyzeOcrBoxes(image.bitmap,1600,true).first
                                        .sortedWith(compareBy<ai.sol.next.vision.OcrBox>{it.topNorm/12}.thenBy{it.leftNorm})
                                        .joinToString("\n"){it.text}.take(120000)
                                }.orEmpty()
                            }
                            if(current()) {
                                recognized=true;text=ocr
                                if(ocr.isBlank())note=tr("本页未识别到文字","No text recognized","Текст не распознан")
                            }
                        } catch(c:CancellationException){throw c}
                        catch(_:Exception){note=error}
                        finally{busy=false}
                    }
                }){Text(tr("本页 OCR","OCR page","OCR страницы"))}
            }
            if(limited)Text(tr("内容超限，仅显示部分内容，已停用整份导出。",
                "Partial preview. Full export is disabled.","Показана только часть данных. Полный экспорт отключен."),
                color=MaterialTheme.colorScheme.error,style=MaterialTheme.typography.bodySmall)
            if(text.isNotBlank())WorkActions {
                TextButton(enabled=!busy && text.length<=100000,onClick={
                    if(current()){clipboard.setText(AnnotatedString(text));note=tr("已复制","Copied","Скопировано")}
                }){Text(tr("复制","Copy","Копировать"))}
                val format=if(ext=="xlsx")"csv" else "txt"
                Button(enabled=!busy && !limited && !exported,onClick={
                    busy=true
                    scope.launch {
                        try {
                            val out=withContext(ai.sol.next.os.SolWorkQueues.documentIo) {
                                checkFile();check(manager.resultHistory.hash(file)==digest)
                                val ref="#${entry.id} · SHA-256 $digest · $origin · ${entry.name}"
                                val body=if(format=="csv")text else "$ref\n\n$text"
                                check(current())
                                manager.saveBytes("docs","Extract_"+digest.take(8)+"_"+(page+1),format,
                                    body.toByteArray(),if(format=="csv")"text/csv" else "text/plain",ref,false)
                            }
                            if(current()){exported=true;note=tr("已存到成果中心","Saved in Results","Сохранено в результатах")+" · "+out.name}
                        } catch(c:CancellationException){throw c}
                        catch(_:Exception){note=tr("保存失败，请重新核对原件","Save failed. Verify the original.","Не удалось сохранить. Проверьте оригинал.")}
                        finally{busy=false}
                    }
                }){Text(when(ext){
                    "pdf"->tr("导出本页 TXT","Save page as TXT","Страница в TXT")
                    "xlsx"->tr("导出本表 CSV","Save sheet as CSV","Лист в CSV")
                    else->tr("导出正文 TXT","Save text as TXT","Текст в TXT")})}
            }
            key(page) {
                val horizontal=rememberScrollState()
                LazyColumn(Modifier.fillMaxWidth().weight(1f),verticalArrangement=Arrangement.spacedBy(8.dp),
                    contentPadding=PaddingValues(bottom=28.dp)) {
                    if(image!=null)item {
                        Image(image.bitmap.asImageBitmap(),origin,Modifier.fillMaxWidth()
                            .aspectRatio(image.bitmap.width.toFloat()/image.bitmap.height))
                    }
                    if(image!=null && text.isNotBlank())itemsIndexed(text.chunked(2000)) {_,part->SelectionContainer {Text(part)}}
                    if(data!=null) {
                        if(ext=="xlsx")item {
                            Text(tr("仅显示原始值，公式按文本处理。最多 500 行、64 列。","Raw values. Formulas stay as text. Up to 500 rows and 64 columns.",
                                "Исходные данные. Формулы как текст. До 500 строк и 64 столбцов."),style=MaterialTheme.typography.bodySmall)
                            if(data.grid.isEmpty())Text(tr("工作表为空","Empty sheet","Пустой лист"))
                        }
                        if(data.paragraphs.any {it.length>4000} || data.grid.any {row->row.any {it.length>1200}})item {
                            Text(tr("长段落或单元格仅显示节选，导出保留已读取的全文。","Long entries are shortened here. Export keeps the loaded text.",
                                "Длинные фрагменты сокращены. Экспорт сохраняет прочитанный текст."),style=MaterialTheme.typography.bodySmall)
                        }
                        itemsIndexed(data.paragraphs) {index,paragraph->
                            SelectionContainer {WorkStep(index+1,if(paragraph.length>4000)paragraph.take(4000)+" …" else paragraph)}
                        }
                        itemsIndexed(data.grid) {index,row->
                            Row(Modifier.fillMaxWidth().horizontalScroll(horizontal),horizontalArrangement=Arrangement.spacedBy(4.dp)) {
                                row.forEachIndexed {col,value->
                                    Surface(Modifier.width(148.dp),color=MaterialTheme.colorScheme.surface,shape=MaterialTheme.shapes.small) {
                                        Column(Modifier.padding(10.dp)) {
                                            Text(ResultOfficeReader.column(col)+(index+1),style=MaterialTheme.typography.labelSmall,color=MaterialTheme.colorScheme.primary)
                                            SelectionContainer {Text(if(value.length>1200)value.take(1200)+" …" else value.ifEmpty {"—"},style=MaterialTheme.typography.bodyMedium)}
                                        }
                                    }
                                }
                            }
                        }
                    }
                    if(digest.isNotEmpty())item {SelectionContainer {Text("SHA-256  $digest",style=MaterialTheme.typography.bodySmall)}}
                }
            }
        }
    }
}
