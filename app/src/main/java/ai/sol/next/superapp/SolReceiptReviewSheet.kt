package ai.sol.next.superapp

import ai.sol.next.SolNextApp
import ai.sol.next.canvas.orbit.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.font.FontWeight
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import java.io.File

@OptIn(ExperimentalMaterial3Api::class)
@Composable internal fun SolReceiptReviewSheet(app:SolNextApp,onDismiss:()->Unit) {
    val language=ai.sol.next.i18n.LocalSolLanguage.current.code.substringBefore('-')
    fun tr(zh:String,en:String,ru:String)=when(language){"en"->en;"ru"->ru;else->zh}
    val owner=remember {app.auth.account.value?.uid};val thread=remember {app.conversations.activeThread().id}
    fun current()=owner==app.auth.account.value?.uid && thread==app.conversations.activeThread().id
    val activeAccount by app.auth.account.collectAsState()
    val activeThread by app.conversations.activeThreadId.collectAsState()
    if(activeAccount?.uid!=owner || activeThread!=thread){LaunchedEffect(Unit){onDismiss()};return}
    val scope=rememberCoroutineScope()
    var rows by remember {mutableStateOf<List<ReceiptReview.Row>>(emptyList())}
    var busy by remember {mutableStateOf(false)}
    var note by remember {mutableStateOf("")}
    var showRaw by remember {mutableStateOf<String?>(null)}
    var leaving by remember {mutableStateOf(false)}
    var exported by remember {mutableStateOf(false)}
    var calendarEvidence by remember {mutableStateOf("")}
    var calendarSource by remember {mutableStateOf<ReceiptCalendar.Capture?>(null)}
    var calendarZone by remember {mutableStateOf<java.time.ZoneId?>(null)}
    fun update(row:ReceiptReview.Row){rows=rows.map {if(it.id==row.id)row else it};exported=false}
    val picker=rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()){uris->
        if(uris.isNotEmpty() && !busy && current()) {
            if(uris.size>12 || rows.size+uris.size>36)note=tr("每批最多 12 份文件，本次最多 36 页。","Up to 12 files per batch and 36 pages per review.","До 12 файлов за раз и 36 страниц за сеанс.")
            else {busy=true;scope.launch {
                try {
                    for(uri in uris) {
                        ensureActive();check(current())
                        if(rows.size>=36){note=tr("已达 36 页，请先导出本批。","36-page limit reached. Export this batch first.","Достигнут предел 36 страниц. Экспортируйте текущую партию.");break}
                        try {
                            val file=app.fileAssistant.importSelectedDocument(uri)
                            val collected=ReceiptLocalOcr.read(app,file,(36-rows.size).coerceAtMost(3))
                            check(current());rows=rows+collected;exported=false
                        } catch(cancel:CancellationException){throw cancel}
                        catch(_:Exception){check(current());rows=rows+ReceiptReview.Row(source=tr("未读取的所选文件","Unread selected file","Не прочитанный выбранный файл"),error=tr("导入或 OCR 失败，请重新选择清晰文件或手动核对。","Import or OCR failed. Choose a clear file or review manually.","Ошибка импорта или OCR. Выберите четкий файл или проверьте вручную."))}
                    }
                } catch(cancel:CancellationException){throw cancel}
                catch(_:Exception){note=tr("账号或会话已变化，请重新打开。","Account or chat changed. Reopen this panel.","Аккаунт или диалог изменился. Откройте снова.")}
                finally{busy=false}
            }}
        }
    }
    val duplicates=ReceiptReview.duplicates(rows)
    val included=rows.filterNot {it.excluded}
    val ready=included.isNotEmpty() && included.all {it.reviewed && ReceiptReview.valid(it)} && duplicates.isEmpty()
    OrbitWorkSheet({if(rows.isEmpty() || exported)onDismiss() else leaving=true}) {
        LazyColumn(Modifier.fillMaxWidth().fillMaxHeight(.94f).padding(18.dp).imePadding(),verticalArrangement=Arrangement.spacedBy(10.dp)) {
            item {
                WorkHeading(tr("图片票据核对","Receipt review","Проверка чеков"),OrbitIconKind.PHOTO)
            }
            item {
                WorkPanel(toned=true) {
                Text(tr("本机 OCR，不发送网络。每份 PDF 仅处理前 3 页。所有识别结果均为候选，请对照原件逐条确认。未识别、失败或重复项不能直接通过。",
                    "On-device OCR, no upload. Only the first 3 PDF pages are processed. All values are candidates. Review each against its source; unread, failed and duplicate items need attention.",
                    "OCR на устройстве без отправки. Обрабатываются первые 3 страницы PDF. Все значения предварительные. Сверьте каждое с оригиналом. Ошибки и повторы требуют проверки."),style=MaterialTheme.typography.bodyMedium)
                Button(enabled=!busy,modifier=Modifier.fillMaxWidth(),onClick={picker.launch(arrayOf("image/*","application/pdf"))}){
                    OrbitIcon(OrbitIconKind.PLUS,MaterialTheme.colorScheme.onPrimary,17.dp)
                    Spacer(Modifier.width(6.dp))
                    Text(tr("批量导入图片或 PDF","Import images or PDFs","Импорт изображений или PDF"))
                }
                }
                if(busy)LinearProgressIndicator(Modifier.fillMaxWidth())
                if(note.isNotBlank())Text(note)
            }
            if(rows.isNotEmpty())item {
                val confirmed=included.count {it.reviewed && it.id !in duplicates && ReceiptReview.valid(it)}
                WorkSection(tr("已核对","Reviewed","Проверено")+"  "+confirmed+" / "+included.size)
                LinearProgressIndicator(progress={confirmed.toFloat()/included.size.coerceAtLeast(1)},modifier=Modifier.fillMaxWidth().padding(vertical=8.dp))
                Text(tr("票号可留空，但无法按票号去重。日期用 YYYY-MM-DD，币种用 CNY、USD、RUB 等。识别不支持的语言请手动修正。",
                    "Invoice ID may be blank, which limits deduplication. Use YYYY-MM-DD and CNY, USD, RUB, etc. Correct unsupported OCR languages manually.",
                    "Номер может быть пустым, что ограничивает поиск повторов. Дата YYYY-MM-DD, валюта CNY, USD, RUB и т. д. Исправьте неподдерживаемый текст вручную."),style=MaterialTheme.typography.bodySmall)
            }
            item {WorkPanel {ReceiptCalendarPanel(app,rows,calendarSource,calendarZone,onSource={data,zone->calendarSource=data;calendarZone=zone;exported=false}){calendarEvidence=it;exported=false}}}
            items(rows,key={it.id}) {row->
                WorkPanel {
                    Text("${row.source} · ${row.page}/${row.pages}",style=MaterialTheme.typography.titleSmall,fontWeight=FontWeight.SemiBold)
                    if(row.pages>rows.count {it.fileId==row.fileId})Text(tr("此 PDF 其余页面尚未采集","Remaining PDF pages were not captured","Остальные страницы PDF не обработаны"),color=MaterialTheme.colorScheme.error)
                    if(row.error.isNotBlank())Text(row.error,color=MaterialTheme.colorScheme.error)
                    if(row.id in duplicates)Text(tr("疑似重复，请打开原件后排除重复项或纠正票号。","Possible duplicate. Check originals, then exclude a copy or correct its ID.","Возможный повтор. Сверьте оригиналы и исключите копию или исправьте номер."),color=MaterialTheme.colorScheme.error)
                    WorkActions {
                        TextButton(enabled=row.fileId.isNotBlank(),onClick={note=app.fileAssistant.openEntryExternally(row.fileId).second}){Text(tr("打开原件","Open original","Открыть оригинал"))}
                        TextButton(onClick={showRaw=if(showRaw==row.id)null else row.id}){Text(tr("识别原文","OCR text","Текст OCR"))}
                    }
                    if(showRaw==row.id)Text(row.raw.ifBlank {tr("没有可用识别文字","No recognized text","Нет распознанного текста")}.take(12000),style=MaterialTheme.typography.bodySmall)
                    listOf(Triple("amount",tr("金额","Amount","Сумма"),row.amount),Triple("currency",tr("币种","Currency","Валюта"),row.currency),
                        Triple("date",tr("日期","Date","Дата"),row.date),Triple("invoice",tr("票号","Invoice ID","Номер чека"),row.invoice)).forEach {(key,label,value)->
                        OutlinedTextField(value,{v->val clean=v.take(80);update(when(key){"amount"->row.copy(amount=clean,reviewed=false);"currency"->row.copy(currency=clean.uppercase(java.util.Locale.ROOT),reviewed=false);"date"->row.copy(date=clean,reviewed=false);else->row.copy(invoice=clean,reviewed=false)})},enabled=!busy && !row.excluded,label={Text(label)},singleLine=true,modifier=Modifier.fillMaxWidth())
                    }
                    Row(verticalAlignment=Alignment.CenterVertically) {Checkbox(row.excluded,{update(row.copy(excluded=it,reviewed=false))},enabled=!busy);Text(tr("排除此项，保留来源记录","Exclude this item; retain its source record","Исключить, сохранив источник"))}
                    Row(verticalAlignment=Alignment.CenterVertically) {Checkbox(row.reviewed,{update(row.copy(reviewed=it))},enabled=!busy && !row.excluded && ReceiptReview.valid(row) && row.fileId.isNotBlank() && row.id !in duplicates);Text(tr("我已对照原件确认本行","I verified this row against the original","Я сверил строку с оригиналом"))}
                }
            }
            item {
                Button(modifier=Modifier.fillMaxWidth(),enabled=ready && !busy && !exported,onClick={busy=true;scope.launch {
                    try {
                        check(current());val snapshot=rows
                        val csv=withContext(Dispatchers.Default){ReceiptReview.csv(snapshot)}
                        val audit=withContext(Dispatchers.Default){
                            val result=ExpenseCsvAudit.audit(csv)
                            buildString {
                                appendLine(tr("报销表核对","Expense audit","Проверка расходов"))
                                result.totals.forEach {(unit,total)->appendLine("$unit · $total")}
                                result.issues.forEach {appendLine(ai.sol.next.i18n.SolLabels.show(it))}
                                appendLine(tr("人工确认数据，未验证票据真实性、税务或报销政策。","User-reviewed data. Receipt authenticity, tax rules and reimbursement policy are not verified.","Данные проверены пользователем. Подлинность чеков, налоги и правила возмещения не проверены."))
                            }
                        }
                        val calendarReport=if(calendarSource!=null && calendarZone!=null)ReceiptCalendar.report(snapshot,checkNotNull(calendarSource),checkNotNull(calendarZone),language) else calendarEvidence.ifBlank {tr("日历尚未读取，未核对票据与日程的关系。","Calendar not read; receipt-to-event relation was not checked.","Календарь не прочитан. Связь расходов с событиями не проверена.")}
                        val timestamp=java.time.Instant.now().toString()
                        val output=withContext(ai.sol.next.os.SolWorkQueues.documentIo) {
                            check(current())
                            val a=app.fileAssistant.saveBytes("docs","票据报销","csv",csv.toByteArray(),"text/csv","用户逐行确认 · $timestamp",false)
                            val b=app.fileAssistant.saveBytes("docs","票据核对与来源","txt",("$timestamp\nCSV ${a.name}\n\n$audit\n\n$calendarReport\n\n"+ReceiptReview.evidence(snapshot)).toByteArray(),"text/plain","本机 OCR 候选与人工修订 · $timestamp",false)
                            a.name+"\n"+b.name
                        }
                        check(current());exported=true;note=tr("已保存 CSV 与核对来源报告，可在成果中心查阅。","CSV and source report saved in Results.","CSV и отчет об источниках сохранены в результатах.")+"\n"+output
                    } catch(cancel:CancellationException){throw cancel}
                    catch(_:Exception){note=tr("导出未全部完成，请到成果中心检查已有文件后重试。","Export incomplete. Check Results before retrying.","Экспорт не завершен. Перед повтором проверьте результаты.")}
                    finally{busy=false}
                }}){Text(tr("导出已确认 CSV 与核对报告","Export reviewed CSV and report","Экспорт проверенного CSV и отчета"))}
                TextButton(enabled=!busy,onClick={if(rows.isEmpty() || exported)onDismiss() else leaving=true}){Text(tr("返回成果中心","Back to Results","Назад к результатам"))}
                Spacer(Modifier.height(24.dp))
            }
        }
    }
    if(leaving)AlertDialog(onDismissRequest={leaving=false},title={Text(tr("退出本次核对？","Leave this review?","Выйти из проверки?"))},text={Text(tr("原件已经导入成果中心。尚未导出的字段修改不会保留。","Originals remain in Results. Unexported field edits will be lost.","Оригиналы останутся в результатах. Изменения без экспорта будут потеряны."))},confirmButton={TextButton({leaving=false;onDismiss()}){Text(tr("退出","Leave","Выйти"))}},dismissButton={TextButton({leaving=false}){Text(tr("继续核对","Continue review","Продолжить проверку"))}})
}

internal object ReceiptLocalOcr {
    suspend fun read(app:SolNextApp,entry:SolFileAssistantManager.SolFileEntry,maxPages:Int):List<ReceiptReview.Row> = withContext(ai.sol.next.os.SolWorkQueues.documentIo) {
        val file=File(entry.filePath)
        val root=File(app.filesDir,"sol_files").canonicalPath+File.separator
        require(file.canonicalPath.startsWith(root) && file.length()<=20*1024*1024)
        val hash=app.fileAssistant.resultHistory.hash(file)
        suspend fun recognize(bitmap:Bitmap,page:Int,pages:Int):ReceiptReview.Row {
            val initial=ReceiptReview.Row(fileId=entry.id,source=entry.name,sha256=hash,page=page,pages=pages)
            return try {
                val boxes=withTimeout(45_000){ai.sol.next.vision.SolVisionEngine.analyzeOcrBoxes(bitmap,1920,true).first}
                val text=boxes.sortedWith(compareBy<ai.sol.next.vision.OcrBox>{it.topNorm/12}.thenBy{it.leftNorm}).joinToString("\n"){it.text}
                ReceiptReview.candidates(initial,text).copy(error=if(text.isBlank())"OCR empty · 手动核对 / Manual review / Ручная проверка" else "")
            } catch(cancel:TimeoutCancellationException){initial.copy(error="OCR timeout · 手动核对 / Manual review / Ручная проверка")}
            catch(cancel:CancellationException){throw cancel}
            catch(_:Exception){initial.copy(error="OCR failed · 手动核对 / Manual review / Ручная проверка")}
            finally{bitmap.recycle()}
        }
        if(entry.mime=="application/pdf" || file.extension.equals("pdf",true)) {
            ParcelFileDescriptor.open(file,ParcelFileDescriptor.MODE_READ_ONLY).use { descriptor->
                PdfRenderer(descriptor).use {pdf->
                    (0 until minOf(pdf.pageCount,maxPages)).map {index->
                        val bitmap=pdf.openPage(index).use {page->
                            val factor=1920f/maxOf(page.width,page.height).coerceAtLeast(1)
                            Bitmap.createBitmap((page.width*factor).toInt().coerceAtLeast(1),(page.height*factor).toInt().coerceAtLeast(1),Bitmap.Config.ARGB_8888).also {it.eraseColor(android.graphics.Color.WHITE);page.render(it,null,null,PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)}
                        }
                        recognize(bitmap,index+1,pdf.pageCount)
                    }
                }
            }
        } else {
            val bitmap=ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)){decoder,info,_->
                val scale=1920f/maxOf(info.size.width,info.size.height).coerceAtLeast(1)
                if(scale<1f)decoder.setTargetSize((info.size.width*scale).toInt().coerceAtLeast(1),(info.size.height*scale).toInt().coerceAtLeast(1))
                decoder.allocator=ImageDecoder.ALLOCATOR_SOFTWARE
            }
            listOf(recognize(bitmap,1,1))
        }
    }
}
