package ai.sol.next.superapp

import ai.sol.next.SolNextApp
import ai.sol.next.canvas.orbit.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.font.FontWeight
import ai.sol.next.i18n.solUi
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
import java.text.SimpleDateFormat
import java.io.File
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SolResultsCenterSheet(app:SolNextApp,onDismiss:()->Unit) {
    val manager=app.fileAssistant
    val uid by app.auth.account.collectAsState()
    val chat by app.conversations.activeThreadId.collectAsState()
    val owner=remember {app.auth.account.value?.uid}
    val thread=remember {app.conversations.activeThread().id}
    fun currentSession()=owner==app.auth.account.value?.uid && thread==app.conversations.activeThread().id
    if(uid?.uid!=owner || chat!=thread){LaunchedEffect(Unit){onDismiss()};return}
    val accountHistory=remember(owner){manager.resultHistory.forAccount(owner)}
    var legacy by remember { mutableStateOf(false) }
    var compareOpen by remember { mutableStateOf(false) }
    var foldersOpen by remember { mutableStateOf(false) }
    var document by remember { mutableStateOf<SolFileAssistantManager.SolFileEntry?>(null) }
    val history=if(legacy)manager.resultHistory else accountHistory
    val files by manager.files.collectAsState()
    val scope=rememberCoroutineScope()
    var receiptOpen by remember {mutableStateOf(false)}
    val receiptLanguage=ai.sol.next.i18n.LocalSolLanguage.current.code.substringBefore('-')
    fun tr(z:String,e:String,r:String)=diffLabel(receiptLanguage,z,e,r)
    val receiptLabel=when(receiptLanguage){"ru"->"Проверка чеков";"en"->"Receipt review";else->"图片票据核对"}
    if(receiptOpen){SolReceiptReviewSheet(app){receiptOpen=false};return}
    var selected by remember { mutableStateOf<String?>(null) }
    var versions by remember { mutableStateOf<List<ArtifactHistory.Revision>>(emptyList()) }
    var source by remember { mutableStateOf("") }
    var output by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var search by remember { mutableStateOf("") }
    var deleting by remember { mutableStateOf<ArtifactHistory.Revision?>(null) }
    var auditFile by remember { mutableStateOf<String?>(null) }
    var versionIssues by remember { mutableStateOf<List<ArtifactHistory.Issue>>(emptyList()) }
    var removingIssue by remember { mutableStateOf<ArtifactHistory.Issue?>(null) }
    suspend fun refresh(){
        val id=selected
        val loaded=withContext(Dispatchers.IO){check(currentSession());history.list(id) to history.issues}
        if(currentSession() && selected==id && legacy==(history===manager.resultHistory)) {
            versions=loaded.first;versionIssues=loaded.second
        }
    }
    suspend fun checkpoint(entry:SolFileAssistantManager.SolFileEntry,accept:Boolean=false) {
        val comment=source.ifBlank {entry.caption}
        withContext(Dispatchers.IO) {
            check(currentSession() && manager.files.value.singleOrNull {it.id==entry.id}==entry)
            val saved=accountHistory.save(entry.id,File(entry.filePath),entry.folder,entry.mime,comment)
            if(accept && currentSession())accountHistory.accept(saved.id)
        }
        if(legacy){versions=emptyList();versionIssues=emptyList();legacy=false}
    }
    fun launch(block:suspend ()->Unit) {
        if(busy || !currentSession())return
        busy=true;message=""
        scope.launch {
            try { check(currentSession());block();if(currentSession())refresh() }
            catch(cancel:CancellationException){throw cancel}
            catch(e:Exception){message=e.message ?: "操作未完成"}
            finally {busy=false}
        }
    }
    val importer=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if(uri!=null) launch {
            val entry=manager.importSelectedDocument(uri);selected=entry.id;source=entry.caption
            output="";message="已导入 ${entry.name}"
        }
    }
    LaunchedEffect(selected,history) {
        versions=emptyList();versionIssues=emptyList()
        output="";auditFile=null
        try {refresh()} catch(cancel:CancellationException){throw cancel}
        catch(e:Exception){versions=emptyList();message=e.message ?: "版本记录暂不可用"}
    }
    LaunchedEffect(Unit) {
        try {withContext(Dispatchers.IO){manager.refreshIndex()}}
        catch(cancel:CancellationException){throw cancel}
        catch(e:Exception){message=e.message ?: "文件列表暂不可用"}
    }
    document?.let { entry->
        ResultOfficeSheet(app,entry,receiptLanguage,::currentSession){document=null}
        return
    }
    if(foldersOpen) {
        SolFolderSheet(app) { count->
            foldersOpen=false
            if(count>0 && currentSession()) {
                selected=null;source="";search="";output="";auditFile=null
                message=tr("已导入 $count 个文件","Imported $count files","Импортировано файлов — $count")
            }
        }
        return
    }
    if(compareOpen) {
        ArtifactCompareSheet(app,history,legacy,receiptLanguage,::currentSession){compareOpen=false}
        return
    }
    val visibleFiles=files.filter { (selected==null || it.id==selected) &&
        (search.isBlank() || it.name.contains(search,true) || it.caption.contains(search,true)) }
    OrbitWorkSheet(onDismiss) {
        LazyColumn(Modifier.fillMaxWidth().fillMaxHeight(.92f).padding(horizontal=18.dp).imePadding(),verticalArrangement=Arrangement.spacedBy(10.dp)) {
            item {
                Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                    WorkHeading(ai.sol.next.i18n.SolLabels.show("成果中心"),OrbitIconKind.FILE,Modifier.weight(1f))
                    TextButton(enabled=!busy,onClick={launch {withContext(Dispatchers.IO){manager.refreshIndex()};message="已刷新"}}) {
                        OrbitIcon(OrbitIconKind.REFRESH,MaterialTheme.colorScheme.primary,16.dp)
                        Spacer(Modifier.width(6.dp))
                        Text(ai.sol.next.i18n.SolLabels.show("刷新"))
                    }
                }
            }
            item {
                WorkPanel(toned=true) {
                    Text(ai.sol.next.i18n.SolLabels.show("管理 Sol 生成或你主动导入的文件。版本保存在本机，恢复会创建新文件。"),style=MaterialTheme.typography.bodyMedium)
                    WorkActions {
                        Button(enabled=!busy,onClick={importer.launch(arrayOf("*/*"))}) {
                            OrbitIcon(OrbitIconKind.PLUS,MaterialTheme.colorScheme.onPrimary,16.dp)
                            Spacer(Modifier.width(6.dp))
                            Text(ai.sol.next.i18n.SolLabels.show("导入文件"))
                        }
                        OutlinedButton(enabled=!busy,onClick={foldersOpen=true}) {
                            OrbitIcon(OrbitIconKind.LAYERS,MaterialTheme.colorScheme.primary,17.dp)
                            Spacer(Modifier.width(6.dp))
                            Text(tr("授权文件夹","Linked folders","Доступ к папкам"))
                        }
                        OutlinedButton(enabled=!busy,onClick={receiptOpen=true}) {
                            OrbitIcon(OrbitIconKind.PHOTO,MaterialTheme.colorScheme.primary,17.dp)
                            Spacer(Modifier.width(6.dp))
                            Text(receiptLabel)
                        }
                    }
                }
            }
            item {
                WorkEntry(tr("版本差异对照","Compare versions","Сравнить версии"),
                    tr("按行或单元格核对，导出脱敏报告","Review lines or cells and save a redacted report","Изменения строк и ячеек, обезличенный отчет"),
                    OrbitIconKind.LAYERS,enabled=!busy) { compareOpen=true }
            }
            item {
                WorkSearch(search,{search=it},ai.sol.next.i18n.SolLabels.show("搜索文件或来源"))
                if(selected!=null)TextButton(enabled=!busy,onClick={selected=null;source=""}){Text(ai.sol.next.i18n.SolLabels.show("返回所有文件"))}
                if(busy)LinearProgressIndicator(Modifier.fillMaxWidth())
                if(message.isNotBlank())Text(solUi(message),color=MaterialTheme.colorScheme.primary)
            }
            if(selected==null)item {
                WorkSection(when(receiptLanguage){"en"->"Files";"ru"->"Файлы";else->solUi("文件")},visibleFiles.size)
            }
            if(visibleFiles.isEmpty() && selected==null)item {
                WorkPanel {
                    Text(when(receiptLanguage){
                        "en"->if(search.isBlank())"Saved and imported files will appear here." else "No matching files"
                        "ru"->if(search.isBlank())"Здесь появятся сохранённые и импортированные файлы." else "Файлы не найдены"
                        else->if(search.isBlank())"保存或导入的文件会出现在这里。" else "没有匹配的文件"
                    },style=MaterialTheme.typography.bodyMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            items(visibleFiles,key={it.id}) { file ->
                val icon=when {
                    file.mime.startsWith("image/")->OrbitIconKind.PHOTO
                    file.mime.startsWith("video/")->OrbitIconKind.PLAY
                    file.name.endsWith(".csv",true)->OrbitIconKind.GRID_LIBRARY
                    else->OrbitIconKind.FILE
                }
                val size=android.text.format.Formatter.formatShortFileSize(app,file.sizeBytes)
                val meta=file.name.substringAfterLast('.',file.folder).uppercase(Locale.ROOT)+" · "+size+
                    (if(file.caption.isBlank()) "" else "\n"+file.caption)
                WorkEntry(file.name,meta,icon,selected=selected==file.id,enabled=!busy) {
                    selected=file.id;source=file.caption
                }
            }
            val current=files.firstOrNull { it.id==selected }
            if(current!=null) {
                if(current.name.substringAfterLast('.',"").lowercase(Locale.ROOT) in setOf("docx","xlsx","pdf"))item {
                    WorkEntry(tr("结构预览与导出","Preview and export","Просмотр и экспорт"),
                        tr("查看正文、单元格或 PDF 页面","Read paragraphs, cells or PDF pages","Абзацы, ячейки и страницы PDF"),
                        OrbitIconKind.FILE,enabled=!busy){document=current}
                }
                item {
                    WorkPanel {
                    OutlinedTextField(value=source,onValueChange={source=it.take(360)},label={Text(ai.sol.next.i18n.SolLabels.show("来源或验收备注"))},modifier=Modifier.fillMaxWidth())
                    WorkActions {
                        Button(enabled=!busy,onClick={launch {checkpoint(current);message="版本已保存并通过 SHA-256 校验"}}){Text(ai.sol.next.i18n.SolLabels.show("保存版本"))}
                        OutlinedButton(enabled=!busy,onClick={launch {checkpoint(current,true);message="已记录你对当前版本的人工验收"}}){Text(ai.sol.next.i18n.SolLabels.show("验收此版本"))}
                    }
                    WorkActions {
                        TextButton(enabled=!busy,onClick={message=manager.openEntryExternally(current.id).second}){Text(ai.sol.next.i18n.SolLabels.show("打开"))}
                        TextButton(enabled=!busy,onClick={message=manager.shareEntry(current.id).second}){Text(ai.sol.next.i18n.SolLabels.show("分享"))}
                        if(current.name.substringAfterLast('.',"").lowercase(Locale.ROOT) !in setOf("docx","xlsx","pdf"))
                        TextButton(enabled=!busy,onClick={launch {val text=manager.resultText(current.id);output=text.take(10000);auditFile=null;if(text.length>10000)message="仅预览前 10000 字符，完整内容请打开文件"}}){Text(ai.sol.next.i18n.SolLabels.show("文本预览"))}
                    }
                    if(current.name.endsWith(".csv",true))Button(enabled=!busy,onClick={launch {
                        output=manager.auditResult(current.id).report();auditFile=current.id
                    }}){Text(ai.sol.next.i18n.SolLabels.show("核对报销 CSV"))}
                    Text(when(receiptLanguage){"en"->"Use amount, currency, date and invoice columns. For images or PDFs, open Receipt review. Export XLSX to CSV first.";"ru"->"Столбцы amount, currency, date и invoice. Изображения и PDF доступны в проверке чеков. XLSX сначала экспортируйте в CSV.";else->"CSV 使用金额、币种、日期、票据号列。图片和 PDF 请使用图片票据核对，XLSX 请先导出 CSV。"},style=MaterialTheme.typography.bodySmall)
                    }
                }
            }
            if(output.isNotBlank()) item {
                Text(output.take(20000),style=MaterialTheme.typography.bodySmall)
                if(output.length>20000)Text(ai.sol.next.i18n.SolLabels.show("界面显示前 20000 字符，保存报告可查看完整结果"),style=MaterialTheme.typography.bodySmall)
                if(auditFile!=null)OutlinedButton(enabled=!busy,onClick={launch {
                    val origin=files.firstOrNull { it.id==auditFile }
                    val report=withContext(Dispatchers.IO){manager.saveBytes("docs","报销核对报告","txt",output.toByteArray(),"text/plain",caption="来源 ${origin?.name.orEmpty()} · 仅表格核对",autoSaveToGallery=false)}
                    message="已保存 ${report.name}"
                }}){Text(ai.sol.next.i18n.SolLabels.show("保存核对报告"))}
            }
            item {
                WorkSection(solUi(if(selected==null)"全部历史版本" else "文件历史版本"),versions.size)
                HistoryScopeChoice(legacy,receiptLanguage,!busy) {
                    versions=emptyList();versionIssues=emptyList();legacy=it
                }
            }
            items(versionIssues,key={"issue/"+it.id}) { issue ->
                Column(Modifier.fillMaxWidth().padding(vertical=6.dp)) {
                    Text(solUi("版本 ${issue.id.take(8)} 无法读取 · ${issue.reason}"),color=MaterialTheme.colorScheme.error)
                    Text(ai.sol.next.i18n.SolLabels.show("其他有效版本仍可使用。删除损坏记录不会修改当前文件。"),style=MaterialTheme.typography.bodySmall)
                    if(issue.id.matches(Regex("[a-f0-9-]{36}")))TextButton(enabled=!busy,onClick={removingIssue=issue}){Text(ai.sol.next.i18n.SolLabels.show("删除此损坏版本"))}
                }
            }
            items(versions,key={it.id}) { r ->
                WorkPanel {
                    Text(solUi(r.name+if(r.accepted)" · 已人工验收" else " · 未验收"))
                    Text(SimpleDateFormat("yyyy-MM-dd HH:mm",Locale.getDefault()).format(Date(r.at))+" · ${r.size} bytes",style=MaterialTheme.typography.bodySmall)
                    Text(r.source.ifBlank { solUi("未填写来源") },style=MaterialTheme.typography.bodySmall)
                    Text("SHA-256 ${r.sha256}",style=MaterialTheme.typography.bodySmall)
                    WorkActions {
                        TextButton(enabled=!busy,onClick={launch {val e=withContext(Dispatchers.IO){history.restoreCopy(r.id,::currentSession).also {manager.refreshIndex()}};message="已恢复为新文件 ${e.name}"}}){Text(ai.sol.next.i18n.SolLabels.show("恢复为新文件"))}
                        TextButton(enabled=!busy,onClick={launch {withContext(Dispatchers.IO){check(currentSession());history.verify(r.id)};message="该历史版本内容完整"}}){Text(ai.sol.next.i18n.SolLabels.show("校验"))}
                        TextButton(enabled=!busy,onClick={deleting=r}){Text(ai.sol.next.i18n.SolLabels.show("删除版本"))}
                    }
                }
            }
            item {Spacer(Modifier.height(28.dp))}
        }
    }
    removingIssue?.let { issue -> AlertDialog(onDismissRequest={removingIssue=null},title={Text(ai.sol.next.i18n.SolLabels.show("删除损坏版本"))},text={Text(solUi("只清理版本 ${issue.id.take(8)} 的记录与残留快照，保留当前文件及其他版本。"))},confirmButton={TextButton(onClick={removingIssue=null;launch {withContext(Dispatchers.IO){check(currentSession());history.remove(issue.id)};message="已清理损坏版本"}}){Text(ai.sol.next.i18n.SolLabels.show("删除"))}},dismissButton={TextButton(onClick={removingIssue=null}){Text(ai.sol.next.i18n.SolLabels.show("取消"))}}) }
    deleting?.let { version -> AlertDialog(onDismissRequest={deleting=null},title={Text(ai.sol.next.i18n.SolLabels.show("删除历史版本"))},text={Text(solUi("将删除 ${version.name} 的这一份快照。当前文件保持原样。"))},confirmButton={TextButton(onClick={deleting=null;launch {withContext(Dispatchers.IO){check(currentSession());history.remove(version.id)};message="已删除该版本"}}){Text(ai.sol.next.i18n.SolLabels.show("删除"))}},dismissButton={TextButton(onClick={deleting=null}){Text(ai.sol.next.i18n.SolLabels.show("取消"))}}) }
}
