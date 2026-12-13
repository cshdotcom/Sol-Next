package ai.sol.next.superapp

import ai.sol.next.SolNextApp
import ai.sol.next.canvas.orbit.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import java.text.DateFormat
import java.util.Date

@Composable internal fun HistoryScopeChoice(legacy:Boolean,lang:String,enabled:Boolean,onChange:(Boolean)->Unit) {
    fun tr(z:String,e:String,r:String)=diffLabel(lang,z,e,r)
    TextButton(enabled=enabled,onClick={onChange(!legacy)}) {
        Text(if(legacy)tr("返回当前账号版本","Back to current account","К версиям текущего аккаунта")
            else tr("打开 0.3.5 本机共用版本","Open shared 0.3.5 versions on this device","Общие версии 0.3.5 на устройстве"))
    }
    if(legacy)Text(tr("旧版本未标记所属账号。新快照存入当前账号。",
        "Older versions have no account label. New snapshots use the current account.",
        "У старых версий нет привязки к аккаунту. Новые сохраняются в текущем аккаунте."),
        color=MaterialTheme.colorScheme.onSurfaceVariant,style=MaterialTheme.typography.bodySmall)
}

@Composable internal fun ArtifactCompareSheet(
    app:SolNextApp, initial:ArtifactHistory, initialLegacy:Boolean, lang:String,
    current:()->Boolean, close:()->Unit,
) {
    fun tr(z:String,e:String,r:String)=diffLabel(lang,z,e,r)
    val scope=rememberCoroutineScope()
    val manager=app.fileAssistant
    val account=remember {if(initialLegacy) manager.resultHistory.forAccount(app.auth.account.value?.uid) else initial}
    var legacy by remember {mutableStateOf(initialLegacy)}
    val history=if(legacy)manager.resultHistory else account
    var versions by remember(history){mutableStateOf<List<ArtifactHistory.Revision>>(emptyList())}
    var first by remember(history){mutableStateOf<ArtifactHistory.Revision?>(null)}
    var second by remember(history){mutableStateOf<ArtifactHistory.Revision?>(null)}
    var query by remember(history){mutableStateOf("")}
    var busy by remember(history){mutableStateOf(true)}
    var result by remember(history){mutableStateOf<ArtifactComparison?>(null)}
    var note by remember(history){mutableStateOf("")}
    var saved by remember(result){mutableStateOf(false)}
    val failure=tr("操作未完成。请检查文件完整性、存储空间和当前账号。",
        "Could not finish. Check file integrity, storage and the active account.",
        "Не удалось завершить. Проверьте файлы, свободное место и аккаунт.")
    LaunchedEffect(history) {
        try {
            val list=withContext(ai.sol.next.os.SolWorkQueues.documentIo) { check(current());history.list() }
            if(current())versions=list
        } catch(c:CancellationException){throw c}
        catch(_:Exception){note=failure}
        finally{busy=false}
    }
    fun run(block:suspend ()->Unit) {
        if(busy || !current())return
        busy=true;note=""
        scope.launch {
            try {check(current());block()}
            catch(c:CancellationException){throw c}
            catch(_:Exception){if(current())note=failure}
            finally{busy=false}
        }
    }
    fun stamp(r:ArtifactHistory.Revision)=DateFormat.getDateTimeInstance(DateFormat.SHORT,DateFormat.MEDIUM).format(Date(r.at))+
        "  ·  ${r.size} B  ·  #${r.id.take(8)}"
    val diff=result
    val a=first; val b=second
    fun back(){if(result!=null){result=null;note=""}else close()}
    OrbitWorkSheet(::back) {
        Column(Modifier.fillMaxWidth().fillMaxHeight(.94f).padding(horizontal=18.dp).imePadding(),
            verticalArrangement=Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment=Alignment.CenterVertically) {
                WorkHeading(tr("版本差异对照","Compare versions","Сравнение версий"),OrbitIconKind.LAYERS,Modifier.weight(1f))
                TextButton(enabled=!busy,onClick=::back){Text(tr("返回","Back","Назад"))}
            }
            if(busy)LinearProgressIndicator(Modifier.fillMaxWidth())
            if(note.isNotBlank())Text(note,color=MaterialTheme.colorScheme.primary,style=MaterialTheme.typography.bodySmall)
            if(diff==null) {
                WorkPanel(toned=true) {
                    Text(tr("依次选择 A 和 B，再点已选项可取消。","Select A, then B. Tap again to deselect.",
                        "Выберите A и B. Повторное нажатие снимает выбор."),style=MaterialTheme.typography.bodyMedium)
                    if(a!=null)Text("A   ${a.name} · #${a.id.take(8)}",maxLines=2)
                    if(b!=null)Text("B   ${b.name} · #${b.id.take(8)}",maxLines=2)
                    if(a!=null && b!=null) {
                        if(a.fileId!=b.fileId)Text(tr("已选两个不同文件的快照","Comparing two different files","Выбраны разные файлы"),
                            style=MaterialTheme.typography.labelMedium)
                        WorkActions {
                            Button(enabled=!busy,onClick={run {
                                val compared=withContext(ai.sol.next.os.SolWorkQueues.documentIo) {check(current());history.compare(a.id,b.id)}
                                if(current())result=compared
                            }}) {Text(tr("对照 A → B","Compare A → B","Сравнить A → B"))}
                            TextButton(enabled=!busy,onClick={first=b;second=a}){Text(tr("互换","Swap","Поменять"))}
                        }
                    }
                }
                WorkSearch(query,{query=it},tr("搜索文件、备注或编号","Search files, notes or IDs","Поиск по имени, заметке или номеру"))
                LazyColumn(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(8.dp),contentPadding=PaddingValues(bottom=24.dp)) {
                    item {HistoryScopeChoice(legacy,lang,!busy){legacy=it}}
                    if(!busy && versions.size<2)item {
                        Text(tr("至少需要两个已保存版本。在成果中心选择文件，点击“保存版本”。",
                            "Choose a file in Results and save a version. Two snapshots are required.",
                            "Выберите файл в результатах и сохраните версию. Для сравнения нужны две версии."))
                    }
                    items(versions.filter {r->query.isBlank() || listOf(r.name,r.source,r.id).any {it.contains(query,true)}},key={it.id}) { r->
                        val prefix=when(r.id){a?.id->"A   ";b?.id->"B   ";else->""}
                        WorkEntry(prefix+r.name,stamp(r)+(if(r.source.isBlank())"" else "\n"+r.source),
                            OrbitIconKind.FILE,selected=prefix.isNotBlank(),enabled=!busy) {
                            when(r.id) {
                                a?.id->{first=b;second=null}
                                b?.id->second=null
                                else->if(a==null)first=r else second=r
                            }
                        }
                    }
                }
            } else {
                val details=rememberLazyListState()
                LazyColumn(Modifier.weight(1f),state=details,verticalArrangement=Arrangement.spacedBy(10.dp),contentPadding=PaddingValues(bottom=24.dp)) {
                    item {
                        WorkPanel(toned=true) {
                            Text(diff.summary(lang),fontWeight=FontWeight.SemiBold)
                            Text("A   "+diff.a.name+"\nB   "+diff.b.name,style=MaterialTheme.typography.bodySmall)
                            if(diff.edits.isNotEmpty())TextButton(onClick={scope.launch {details.scrollToItem(diff.edits.size+2)}}) {
                                Text(tr("查看指纹与恢复副本","View checksums and restore copies","Хеши и восстановление копий"))
                            }
                            Text(diff.privacy(lang),style=MaterialTheme.typography.bodySmall)
                            Button(enabled=!busy && !saved,onClick={run {
                                val file=withContext(ai.sol.next.os.SolWorkQueues.documentIo){
                                    history.exportComparison(diff,lang,current).also {manager.refreshIndex()}
                                }
                                if(current()){saved=true;note=tr("已存到成果中心","Saved in Results","Сохранено в результатах")+" · "+file.name}
                            }}){Text(tr("导出脱敏报告","Save redacted report","Сохранить обезличенный отчет"))}
                        }
                    }
                    if(diff.edits.isNotEmpty())item {
                        WorkSection(tr("变动详情","Changes","Изменения"))
                        Text(tr("编号从 1 开始，CSV 表头也计一行。仅在本机显示原文。",
                            "Numbering starts at 1, including CSV headers. Original values are shown locally.",
                            "Нумерация с 1, включая заголовок CSV. Значения видны только на устройстве."),style=MaterialTheme.typography.bodySmall)
                    }
                    items(diff.edits) { edit ->
                        WorkPanel {
                            Text(edit.location(),fontFamily=FontFamily.Monospace,color=MaterialTheme.colorScheme.primary)
                            val start=remember(edit) {
                                (edit.before.orEmpty().commonPrefixWith(edit.after.orEmpty()).length-240).coerceAtLeast(0)
                            }
                            listOf("−" to edit.before,"+" to edit.after).forEach { (mark,raw)->
                                if(raw!=null)SelectionContainer {
                                    val value=if(raw.isEmpty())"∅" else (if(start>0)"… " else "")+
                                        raw.substring(start,minOf(start+900,raw.length))+(if(raw.length>start+900)" …" else "")
                                    Text("$mark  $value",style=MaterialTheme.typography.bodyMedium)
                                }
                            }
                        }
                    }
                    item {
                        WorkSection(tr("来源与校验","Sources and checksums","Источники и проверка"))
                        Text(tr("恢复副本会进入本机共用文件助手，原件保留。","Restored copies go to the shared local file manager. Originals are preserved.",
                            "Копии попадут в общий файловый менеджер устройства. Оригиналы сохраняются."),style=MaterialTheme.typography.bodySmall)
                    }
                    items(listOf(diff.a,diff.b),key={it.id}) {r->
                        WorkPanel {
                            Text((if(r.id==diff.a.id)"A  " else "B  ")+r.name,fontWeight=FontWeight.SemiBold)
                            Text(stamp(r),style=MaterialTheme.typography.bodySmall)
                            if(r.source.isNotBlank())Text(r.source,style=MaterialTheme.typography.bodySmall)
                            SelectionContainer { Text("SHA-256  ${r.sha256}",fontFamily=FontFamily.Monospace,style=MaterialTheme.typography.bodySmall) }
                            OutlinedButton(enabled=!busy,onClick={run {
                                val file=withContext(ai.sol.next.os.SolWorkQueues.documentIo){history.restoreCopy(r.id,current).also {manager.refreshIndex()}}
                                if(current())note=tr("已恢复副本","Restored as a copy","Копия восстановлена")+" · "+file.name
                            }}){Text(tr("恢复为新文件","Restore as new file","Восстановить копию"))}
                        }
                    }
                }
            }
        }
    }
}
