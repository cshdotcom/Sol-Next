package ai.sol.next.superapp

import ai.sol.next.SolNextApp
import ai.sol.next.canvas.orbit.*
import ai.sol.next.i18n.LocalSolLanguage
import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import java.text.DateFormat
import java.util.Date

private class FolderWords(private val language:String) {
    operator fun invoke(zh:String,en:String,ru:String)=when(language.substringBefore('-')){"ru"->ru;"en"->en;else->zh}
    val title get()=invoke("授权文件夹","Linked folders","Доступ к папкам")
    val back get()=invoke("返回","Back","Назад")
    val cancel get()=invoke("取消","Cancel","Отмена")
    val refresh get()=invoke("刷新","Refresh","Обновить")
    val replace get()=invoke("重新选择","Reselect","Выбрать заново")
    val remove get()=invoke("移除","Remove","Удалить из списка")
    val unavailable get()=invoke("无法读取，请重新选择或移除。","Unavailable. Reselect or remove this folder.","Нет доступа. Выберите папку заново или удалите её из списка.")
    val types get()=listOf(invoke("全部","All","Все"),"PDF",invoke("文档","Docs","Документы"),
        invoke("表格","Sheets","Таблицы"),invoke("图片","Images","Фото"),
        invoke("影音","Media","Медиа"),invoke("其他","Other","Другие"))
}

@Composable internal fun SolFolderSheet(app:SolNextApp,close:(Int)->Unit) {
    val lang=LocalSolLanguage.current.code
    val t=remember(lang){FolderWords(lang)}
    val account by app.auth.account.collectAsState()
    val activeThread by app.conversations.activeThreadId.collectAsState()
    val owner=remember {app.auth.account.value?.uid}
    val thread=remember {app.conversations.activeThread().id}
    fun current()=owner==app.auth.account.value?.uid && thread==app.conversations.activeThreadId.value
    if(account?.uid!=owner || activeThread!=thread) {
        LaunchedEffect(Unit){close(0)}
        return
    }
    val access=remember {FolderAccess(app,owner,::current)}
    val scope=rememberCoroutineScope()
    var links by remember {mutableStateOf<List<FolderCatalog.Listed>>(emptyList())}
    var opened by remember {mutableStateOf<FolderCatalog.Link?>(null)}
    var removing by remember {mutableStateOf<FolderCatalog.Link?>(null)}
    var changeId by rememberSaveable {mutableStateOf<String?>(null)}
    var busy by remember {mutableStateOf(false)}
    var message by remember {mutableStateOf("")}
    var imported by remember {mutableIntStateOf(0)}
    fun perform(action:suspend ()->Unit) {
        if(busy || !current())return
        busy=true;message=""
        scope.launch {
            try { action() }
            catch(c:CancellationException){throw c}
            catch(_:Exception){message=t("无法更新目录，请确认系统授予读取权限后重试。",
                "Cannot update the folder. Check read access and try again.",
                "Не удалось обновить папку. Проверьте разрешение на чтение и повторите попытку.")}
            finally {
                try {if(isActive && current())links=access.list()}
                catch(c:CancellationException){throw c}
                catch(_:Exception){message=t("目录记录暂不可读，已保留原记录。","Folder records unavailable. Originals retained.","Список папок недоступен. Данные сохранены.")}
                finally{busy=false}
            }
        }
    }
    LaunchedEffect(Unit){perform {}}
    val picker=rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result->
        val uri=result.data?.data
        val id=changeId
        changeId=null
        if(result.resultCode==Activity.RESULT_OK && uri!=null && current())perform {
            val old=id?.let { key->access.list().single {it.link.id==key}.link }
            opened=access.select(uri,old)
        }
    }
    fun choose(old:FolderCatalog.Link?) {
        if(busy || !current())return
        changeId=old?.id
        val intent=Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
                Intent.FLAG_GRANT_PREFIX_URI_PERMISSION)
            if(old!=null)putExtra(DocumentsContract.EXTRA_INITIAL_URI,Uri.parse(old.tree))
        }
        try {picker.launch(intent)}
        catch(_:Exception){changeId=null;message=t("系统目录选择器不可用。","System folder picker unavailable.","Системный выбор папок недоступен.")}
    }
    val folder=opened
    if(folder!=null) {
        key(folder.id,folder.tree) {
            FolderFiles(app,folder,access,t,{imported++},{opened=null;perform {}})
        }
        return
    }
    OrbitWorkSheet({close(imported)}) {
        LazyColumn(Modifier.fillMaxWidth().fillMaxHeight(.92f).padding(horizontal=18.dp).testTag("sol-linked-folders"),
            verticalArrangement=Arrangement.spacedBy(10.dp),contentPadding=PaddingValues(bottom=24.dp)) {
            item {Row(verticalAlignment=Alignment.CenterVertically) {
                WorkHeading(t.title,OrbitIconKind.LAYERS,Modifier.weight(1f))
                TextButton({close(imported)}){Text(t.back)}
            }}
            item {WorkPanel(toned=true) {
                Text(t("只保存你选择的目录的读取权限。点开后在后台检索子目录，仅勾选并确认的文件会复制到本机共用成果中心。",
                    "Only read access is saved. Open a folder to search its subfolders. Only files you select and confirm are copied to shared local Results.",
                    "Сохраняется только доступ на чтение. Откройте папку для поиска во вложенных папках. После подтверждения выбранные файлы попадут в общие результаты устройства."),
                    style=MaterialTheme.typography.bodyMedium)
                WorkActions {
                    Button(onClick={choose(null)},enabled=!busy,modifier=Modifier.testTag("sol-folder-add")) {
                        OrbitIcon(OrbitIconKind.PLUS,MaterialTheme.colorScheme.onPrimary,16.dp)
                        Spacer(Modifier.width(6.dp))
                        Text(t("添加文件夹","Add folder","Добавить папку"))
                    }
                    TextButton({perform {}},enabled=!busy){Text(t.refresh)}
                }
            }}
            if(busy)item {LinearProgressIndicator(Modifier.fillMaxWidth())}
            if(message.isNotBlank())item {Text(message,color=MaterialTheme.colorScheme.error)}
            if(imported>0)item {Text(t("已导入 $imported 个文件","Imported $imported files","Импортировано файлов — $imported"))}
            if(links.isNotEmpty())item {WorkSection(t("当前账号的目录","Folders for this account","Папки этого аккаунта"),links.size)}
            items(links,key={it.link.id}) { item->
                Column {
                    WorkEntry(item.link.title,if(item.readable)t("只读 · 含子目录","Read only · Includes subfolders","Чтение · С подпапками") else t.unavailable,
                        OrbitIconKind.FILE,enabled=!busy && item.readable){opened=item.link}
                    WorkActions {
                        TextButton({choose(item.link)},enabled=!busy){Text(t.replace)}
                        TextButton({removing=item.link},enabled=!busy){Text(t.remove,color=MaterialTheme.colorScheme.error)}
                    }
                }
            }
        }
    }
    removing?.let {link->
        AlertDialog(onDismissRequest={removing=null},title={Text(link.title)},
            text={Text(t("移除后，此账号不再检索该目录。仅由此关联持有的读取授权会释放，原文件及已导入副本保留。",
                "This account will stop searching the folder. Read access is released if no other link needs it. Originals and imported copies are kept.",
                "Аккаунт больше не будет искать файлы в этой папке. Если доступ не нужен другим подключениям, он будет отозван. Оригиналы и копии сохранятся."))},
            confirmButton={TextButton({removing=null;perform {access.remove(link)}}){Text(t.remove)}},
            dismissButton={TextButton({removing=null}){Text(t.cancel)}})
    }
}

@Composable private fun FolderFiles(app:SolNextApp,folder:FolderCatalog.Link,access:FolderAccess,t:FolderWords,
    copied:()->Unit,back:()->Unit) {
    val scope=rememberCoroutineScope()
    var running by remember {mutableStateOf<Job?>(null)}
    var scan by remember {mutableStateOf<FolderSearch.Scan?>(null)}
    var progress by remember {mutableStateOf("")}
    var message by remember {mutableStateOf("")}
    var query by remember {mutableStateOf("")}
    var filter by remember {mutableIntStateOf(0)}
    var recent by remember {mutableStateOf(false)}
    var selected by remember {mutableStateOf(emptySet<String>())}
    var imported by remember {mutableStateOf(emptySet<String>())}
    var confirm by remember {mutableStateOf(false)}
    var selectionOnly by remember {mutableStateOf(false)}
    var filtered by remember {mutableStateOf(emptyList<FolderSearch.Item>())}
    val busy=running!=null
    val all=scan?.files.orEmpty()
    val chosen=remember(all,selected){all.filter {it.node.id in selected}}
    val visible=if(selectionOnly)chosen else filtered
    fun scanFolder() {
        if(running!=null)return
        scan=null;message="";progress="";selected=emptySet();imported=emptySet();selectionOnly=false
        running=scope.launch {
            try {
                scan=access.scan(folder){dirs,files->
                    progress=t("已检索 $dirs 个目录 · $files 个文件","$dirs folders · $files files","Папок — $dirs · Файлов — $files")
                }
            } catch(c:CancellationException){message=t("已停止检索","Search stopped","Поиск остановлен");throw c}
            catch(_:Exception){message=t.unavailable}
            finally {running=null;progress=""}
        }
    }
    LaunchedEffect(folder){scanFolder()}
    LaunchedEffect(all,query,filter,recent) {
        filtered=emptyList()
        if(query.isNotBlank())delay(100)
        filtered=withContext(Dispatchers.Default){FolderSearch.filter(all,query,FolderSearch.Kind.entries[filter],recent)}
    }
    fun importChecked() {
        if(running!=null || chosen.isEmpty())return
        val batch=chosen.toList()
        message=""
        running=scope.launch {
            var count=0;var remaining=FolderSearch.MAX_BATCH
            try {
                for((i,item) in batch.withIndex()) {
                    ensureActive()
                    progress=t("正在导入","Importing","Импорт")+"  ${i+1} / ${batch.size}"
                    try {
                        val entry=access.importItem(folder,item,remaining)
                        remaining-=entry.sizeBytes.toInt()
                        imported=imported+item.node.id;selected=selected-item.node.id
                        count++;copied()
                    } catch(c:CancellationException){throw c}
                    catch(_:SecurityException){break}
                    catch(_:Exception){/* Leave the failed item selected for an explicit retry. */}
                }
            } finally {
                val failed=batch.size-count
                message=t("已导入 $count 个文件","Imported $count files","Импортировано файлов — $count")+
                    if(failed>0)t("。未导入 $failed 项，已保留勾选。请检查授权、文件变化或大小限制。",
                        ". $failed not imported, still selected. Check permissions, changes or size limits.",
                        ". Не импортировано — $failed. Выбор сохранён. Проверьте разрешение, изменения и размер.") else ""
                if(failed==0)selectionOnly=false
                running=null;progress=""
            }
        }
    }
    OrbitWorkSheet(back) {
        Column(Modifier.fillMaxWidth().fillMaxHeight(.94f).padding(horizontal=16.dp).imePadding().testTag("sol-folder-files"),
            verticalArrangement=Arrangement.spacedBy(7.dp)) {
            Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                TextButton(back){Text(t.back)}
                Text(folder.title,Modifier.weight(1f),maxLines=2,overflow=TextOverflow.Ellipsis,
                    fontWeight=FontWeight.SemiBold,style=MaterialTheme.typography.titleMedium)
                if(busy)TextButton({running?.cancel()}){Text(t.cancel)}
                else TextButton({scanFolder()}){Text(t.refresh)}
            }
            if(busy)LinearProgressIndicator(Modifier.fillMaxWidth())
            if(progress.isNotBlank())Text(progress,style=MaterialTheme.typography.bodySmall)
            if(message.isNotBlank())Text(message,style=MaterialTheme.typography.bodyMedium,color=MaterialTheme.colorScheme.primary)
            val report=scan
            if(report==null) {
                if(!busy)OutlinedButton(back){Text(t("返回目录，重新选择或移除","Manage folder access","Управление доступом"))}
            } else {
                if(!selectionOnly) {
                    WorkSearch(query,{query=it.take(120)},t("搜索文件名或子目录","Search names or folders","Поиск по имени или папке"),
                        Modifier.testTag("sol-folder-search"))
                    WorkTabs(t.types,filter){filter=it}
                }
                Row(verticalAlignment=Alignment.CenterVertically) {
                    Text("${visible.size} / ${all.size}",Modifier.weight(1f),color=MaterialTheme.colorScheme.onSurfaceVariant)
                    if(!selectionOnly)TextButton({recent=!recent}) {
                        Text(if(recent)t("最近修改 ↓","Recent ↓","Недавние ↓") else t("按名称","Name","По имени"))
                    }
                    if(selected.isNotEmpty() || selectionOnly)TextButton({selectionOnly=!selectionOnly}) {
                        Text(if(selectionOnly)t("全部","All","Все") else t("已选","Selected","Выбрано")+" · ${selected.size}")
                    }
                }
                val list=rememberLazyListState()
                LaunchedEffect(query,filter,recent,selectionOnly){list.scrollToItem(0)}
                LazyColumn(Modifier.weight(1f).fillMaxWidth(),state=list,verticalArrangement=Arrangement.spacedBy(6.dp)) {
                    if(report.truncated || report.inaccessible>0)item {
                        Text(t("结果不完整。请刷新或缩小目录范围。最多检索 10,000 项、600 个目录、32 层。",
                            "Partial results. Refresh or choose a smaller folder. Limit 10,000 entries, 600 folders and 32 levels.",
                            "Список неполный. Обновите или выберите меньшую папку. До 10 000 записей, 600 папок и 32 уровней."),
                            color=MaterialTheme.colorScheme.error,style=MaterialTheme.typography.bodySmall)
                    }
                    if(visible.isEmpty())item {Text(t("没有匹配的文件","No matching files","Нет подходящих файлов"))}
                    items(visible,key={it.node.id}) {item->
                        val n=item.node
                        val checked=n.id in selected
                        val done=n.id in imported
                        val enabled=!busy && !done && !item.oversized && (checked || selected.size<FolderSearch.MAX_PICK)
                        Surface(color=if(checked)MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface,
                            shape=MaterialTheme.shapes.medium) {
                            Row(Modifier.fillMaxWidth().toggleable(checked,enabled,Role.Checkbox) {
                                selected=if(it)selected+n.id else selected-n.id
                            }.padding(end=12.dp,top=7.dp,bottom=7.dp),verticalAlignment=Alignment.CenterVertically) {
                                Checkbox(checked=checked || done,onCheckedChange=null,enabled=enabled,modifier=Modifier.size(44.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(n.name,style=MaterialTheme.typography.titleSmall,maxLines=3,overflow=TextOverflow.Ellipsis)
                                    if(item.folder.isNotBlank())Text(item.folder,maxLines=2,overflow=TextOverflow.Ellipsis,
                                        style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                                    Text(listOfNotNull(n.bytes?.let {android.text.format.Formatter.formatShortFileSize(app,it)},
                                        n.modified?.let {DateFormat.getDateInstance(DateFormat.SHORT).format(Date(it))},
                                        when {done->t("已导入","Imported","Импортировано");item.oversized->"> 20 MiB";else->null})
                                        .joinToString(" · "),style=MaterialTheme.typography.labelSmall)
                                }
                            }
                        }
                    }
                }
                if(selected.isNotEmpty())WorkActions {
                    Button(enabled=!busy,onClick={confirm=true},modifier=Modifier.testTag("sol-folder-import")) {
                        Text(t("导入所选","Import selected","Импортировать")+"  ${selected.size} / ${FolderSearch.MAX_PICK}")
                    }
                    TextButton(enabled=!busy,onClick={selected=emptySet();selectionOnly=false}){Text(t("清空选择","Clear selection","Снять выбор"))}
                }
                else Text(t("每批最多 20 个文件，单个不超过 20 MiB，合计 100 MiB。","Up to 20 files, 20 MiB each and 100 MiB total.",
                    "До 20 файлов, до 20 МиБ каждый и 100 МиБ всего."),style=MaterialTheme.typography.bodySmall)
            }
        }
    }
    if(confirm)AlertDialog(onDismissRequest={confirm=false},
        title={Text(t("导入 ${chosen.size} 个文件？","Import ${chosen.size} files?","Импортировать файлов — ${chosen.size}?"))},
        text={LazyColumn(Modifier.heightIn(max=320.dp),verticalArrangement=Arrangement.spacedBy(7.dp)) {
            item {Text(t("仅复制到本机共用成果中心。其他账号也能看到副本。移除目录后，副本仍保留。",
                "Copies go to shared Results on this device. Other accounts can see them. Removing the folder keeps the copies.",
                "Копии доступны другим аккаунтам на этом устройстве. После удаления папки из списка копии сохраняются."))}
            items(chosen,key={it.node.id}){entry->Text(listOf(entry.folder,entry.node.name).filter(String::isNotBlank).joinToString("/"),
                style=MaterialTheme.typography.bodySmall)}
        }},
        confirmButton={Button(onClick={confirm=false;importChecked()}){Text(t("确认导入","Import","Импортировать"))}},
        dismissButton={TextButton({confirm=false}){Text(t.cancel)}})
}
