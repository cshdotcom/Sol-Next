package ai.sol.next.canvas.orbit

import ai.sol.next.SolNextApp
import ai.sol.next.core.plugins.SolPluginPlazaSpec
import ai.sol.next.core.plugins.SolPluginPlazaSpec.SolPluginManifest
import ai.sol.next.core.plugins.SolPluginSources
import ai.sol.next.core.plugins.SolHttpTool
import ai.sol.next.i18n.solTr
import ai.sol.next.plugins.SolAppHandoffSheet
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

internal data class ExtensionRequest(val id:String="",val argument:String="",val tab:Int=0)
private data class Review(val title:String,val details:String,val commit:suspend ()->String)

/** Single review surface for local files, federated catalogs and existing installations. */
@Composable
internal fun SolExtensionHub(
    app:SolNextApp, initial:ExtensionRequest, dark:Boolean, onClose:()->Unit,
    onDraft:(String)->Unit,onPlaza:()->Unit
) {
    val host=app.universalPlugins
    val state by host.persisted.collectAsState()
    val scope=rememberCoroutineScope()
    var tab by remember { mutableIntStateOf(initial.tab) }
    var selected by remember { mutableStateOf(initial.id) }
    var query by remember { mutableStateOf(if(tab==1)initial.argument.take(2048) else "") }
    var preview by remember { mutableStateOf<SolPluginSources.Preview?>(null) }
    var message by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(false) }
    var review by remember { mutableStateOf<Review?>(null) }
    var handoff by remember { mutableStateOf(false) }
    var incoming by remember { mutableStateOf(false) }
    var output by remember { mutableStateOf("") }
    var exportItem by remember { mutableStateOf<SolPluginManifest?>(null) }
    val current=state.plazaManifests.firstOrNull{it.id==selected}
    fun work(block:suspend ()->String) {
        if(loading)return
        loading=true
        message=""
        scope.launch {
            try { message=block() }
            catch(c:CancellationException){throw c}
            catch(_:Exception){message="未完成，请检查文件、网络或服务配置。 / Check the file or connection."}
            finally { loading=false }
        }
    }
    fun previewSource(value:String,expected:String?=null,hash:String?=null) {
        preview=null
        work {
            val result=withContext(Dispatchers.IO){SolPluginSources.preview(value,expectedSha256=hash)}
            val picked=if(expected==null)result else result.copy(entries=result.entries.filter{it.manifest?.id==expected})
            preview=picked
            picked.error ?: if(picked.entries.isEmpty() && picked.sources.isEmpty()) "没有找到对应插件 / No matching plugin" else ""
        }
    }
    val open=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()){ uri->
        if(uri!=null)work {
            val read=withContext(Dispatchers.IO) {
                checkNotNull(app.contentResolver.openInputStream(uri)).use { input->
                    val out=ByteArrayOutputStream()
                    val buffer=ByteArray(8192)
                    while(true) {
                        val n=input.read(buffer)
                        if(n<0)break
                        if(out.size()+n>SolPluginSources.MAX_BYTES)return@withContext null
                        out.write(buffer,0,n)
                    }
                    SolPluginSources.importText(out.toString("UTF-8"))
                }
            }
            preview=read
            if(read==null)"文件超过 512 KiB / File too large" else read.error.orEmpty()
        }
    }
    val save=rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")){ uri->
        val manifest=exportItem
        exportItem=null
        if(uri!=null && manifest!=null)work {
            withContext(Dispatchers.IO) {
                checkNotNull(app.contentResolver.openOutputStream(uri,"wt")).bufferedWriter().use {
                    it.write(SolPluginPlazaSpec.toManifestJson(manifest.copy(verified=false,downloads=0,stars=0)))
                }
            }
            "已导出 / Exported"
        }
    }
    fun beginInstall(entry:SolPluginSources.Entry) {
        val candidate=entry.manifest?.copy(verified=false) ?: return
        val installed=state.plazaManifests.firstOrNull{it.id==candidate.id}
        val oldSource=state.origins[candidate.id]
        review=Review(if(installed==null)"安装插件 / Install" else "替换已安装版本 / Replace version",
            buildString {
                appendLine(candidate.name+" · "+candidate.id)
                appendLine(listOfNotNull(installed?.version,candidate.version).joinToString(" → "))
                if(oldSource!=null && oldSource!=entry.source)appendLine("来源已改变 / Source changed\n"+oldSource)
                appendLine(entry.source);appendLine("SHA-256 "+entry.sha256)
                appendLine(candidate.permissions.joinToString())
                if(candidate.mcpEndpointUrl.isNotBlank())appendLine("MCP · "+candidate.mcpEndpointUrl)
                candidate.httpTools.forEach{appendLine(it.method+" "+it.endpoint)}
                appendLine("安装后可在本机使用。请核对来源和请求权限。 / Review the source and permissions.")
            }) {
            if(host.installedPlazaPlugins().firstOrNull{it.id==candidate.id}!=installed)
                "插件已变化，请重新预览 / Preview again"
            else {
                val installedResult=host.installPlazaPlugin(candidate,entry.source,entry.sha256)
                if(installedResult.first){tab=0;selected=candidate.id;preview=null;output=""}
                installedResult.second
            }
        }
    }

    Dialog(onDismissRequest=onClose,properties=DialogProperties(usePlatformDefaultWidth=false)) {
        Surface(Modifier.fillMaxWidth(.96f).fillMaxHeight(.92f).testTag("extension-hub"),shape=MaterialTheme.shapes.extraLarge) {
            Column(Modifier.padding(16.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
                    Text(solTr("插件工作台","Plugin workspace"),modifier=Modifier.weight(1f),style=MaterialTheme.typography.titleLarge)
                    TextButton(onClick=onClose){Text(solTr("完成","Done"))}
                }
                Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                    listOf(solTr("已安装","Installed")+" "+state.plazaManifests.size,solTr("导入","Import"),solTr("应用互联","Connect")).forEachIndexed{ i,title->
                        FilterChip(selected=tab==i,onClick={tab=i;message="";output=""},label={Text(title)})
                    }
                    TextButton(onClick=onPlaza){Text(solTr("浏览广场","Browse"))}
                }
                if(loading)LinearProgressIndicator(Modifier.fillMaxWidth())
                if(message.isNotBlank()) SelectionContainer { Text(message.take(700),style=MaterialTheme.typography.bodySmall,maxLines=6) }
                key(tab,selected) {
                    LazyColumn(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(10.dp)) {
                        when(tab) {
                            0-> {
                                if(current==null) {
                                    if(state.plazaManifests.isEmpty()) item {
                                        Text(solTr("从文件、GitHub 或自己的目录添加插件。也可以浏览开源广场。","Add a file, GitHub project or private catalog, or browse the plaza."))
                                        Button(onClick={tab=1}){Text(solTr("添加第一个插件","Add a plugin"))}
                                    }
                                    items(state.plazaManifests,key={it.id}){ m->
                                        val enabled=state.customPlugins.any{it.id==m.id && it.enabled}
                                        Card(onClick={selected=m.id;output=""},modifier=Modifier.fillMaxWidth()) {
                                            Row(Modifier.fillMaxWidth().padding(14.dp)) {
                                                Column(Modifier.weight(1f)) {
                                                    Text(m.name,style=MaterialTheme.typography.titleMedium)
                                                    Text(m.version+" · "+m.kind+"  "+m.slashCommands.take(3).joinToString(),maxLines=2)
                                                    Text(m.tagline,maxLines=2,style=MaterialTheme.typography.bodySmall)
                                                }
                                                Switch(enabled,{host.togglePlugin(m.id,it)})
                                            }
                                        }
                                    }
                                } else {
                                    val m=current
                                    val enabled=state.customPlugins.any{it.id==m.id && it.enabled}
                                    item {
                                        TextButton(onClick={selected="";output=""}) { Text("‹ "+solTr("全部插件","All plugins")) }
                                        Text(m.name+" · "+m.version,style=MaterialTheme.typography.titleMedium)
                                        Text(m.tagline,maxLines=4)
                                        Row {Switch(enabled,{host.togglePlugin(m.id,it)});TextButton(onClick={exportItem=m;save.launch(m.id+".sol-plugin.json")}){Text(solTr("导出","Export"))}
                                            TextButton(onClick={review=Review("提交到公开广场 / Public submission",
                                                "将公开整份清单，包含规则、接口地址和作者信息。请先检查原文，勿含密钥。\nThe full manifest, endpoints and author will be public.\n"+SolPluginPlazaSpec.toManifestJson(m)){
                                                app.socialPlaza.submitPluginToPlaza(m.copy(verified=false,downloads=0,stars=0)).message
                                            }}){Text(solTr("提交","Submit"))}}
                                        SelectionContainer {Text(listOfNotNull(m.id,state.origins[m.id],state.hashes[m.id]).joinToString("\n"),style=MaterialTheme.typography.bodySmall)}
                                    }
                                    item {
                                        Row(Modifier.horizontalScroll(rememberScrollState())) {
                                            state.origins[m.id]?.let { url->
                                                TextButton(onClick={tab=1;query=url;previewSource(url,m.id)},enabled=!loading){Text(solTr("检查更新","Check updates"))}
                                            }
                                            state.previous[m.id]?.let { prev->
                                                TextButton(onClick={review=Review("恢复 / Restore",m.version+" → "+prev.version+"\n"+SolPluginPlazaSpec.toManifestJson(prev)){
                                                    host.restorePrevious(m.id).second
                                                }}){Text(solTr("回退","Restore"))}
                                            }
                                            TextButton(onClick={review=Review("移除 / Remove",m.name){
                                                host.uninstallPlazaPlugin(m.id);selected="";"已移除 / Removed"
                                            }}){Text(solTr("卸载","Uninstall"))}
                                        }
                                    }
                                    item {
                                        ExtensionLaunch(m,enabled,initial.argument.takeIf {initial.id==m.id && initial.tab==0}.orEmpty(),onDraft) { tool,input,token->
                                            review=Review("调用 / Run",tool.name+"\n"+tool.method+" "+tool.endpoint+"\n"+tool.rpcMethod+"\n"+input){
                                                val still=host.installedPlazaPlugins().find {it.id==m.id}
                                                if(still!=m || !host.isPluginEnabled(m.id)) "插件已更改 / Plugin changed"
                                                else {
                                                    output=tool.call(input,token)
                                                    if(output.isBlank())"服务已响应 / No content" else ""
                                                }
                                            }
                                        }
                                    }
                                    if(output.isNotEmpty())item{
                                        Text(solTr("服务返回","Response"),style=MaterialTheme.typography.titleMedium)
                                        SelectionContainer{Text(output.take(2000),maxLines=16)}
                                        TextButton(onClick={onDraft(output)}){Text(solTr("带回草稿","Use as draft"))}
                                    }
                                    item{ManifestViewer(m)}
                                }
                            }
                            1-> {
                                item {
                                    Text(solTr("GitHub 仓库、HTTPS 清单、目录、MCP、OpenAPI 或 SKILL.md","GitHub, HTTPS manifests, catalogs, MCP, OpenAPI or SKILL.md"))
                                    OutlinedTextField(query,{if(it.length<=8192){query=it;preview=null} else message="长清单请从文件导入 / Open long manifests from a file"},label={Text(solTr("地址或清单","Source or manifest"))},maxLines=4,modifier=Modifier.fillMaxWidth())
                                    Row(Modifier.horizontalScroll(rememberScrollState())) {
                                        Button(onClick={previewSource(query)},enabled=!loading && query.isNotBlank()){Text(solTr("预览","Preview"))}
                                        TextButton(onClick={preview=null;open.launch(arrayOf("*/*"))},enabled=!loading){Text(solTr("从文件导入","Open file"))}
                                        TextButton(onClick={query=SolPluginPlazaSpec.GITHUB_REGISTRY_RAW_URL;previewSource(query)},enabled=!loading){Text("GitHub")}
                                    }
                                }
                                preview?.let { view->
                                    items(view.warnings){Text(it,maxLines=5)}
                                    items(view.sources) { link->
                                        OutlinedButton(onClick={query=link.url;previewSource(link.url,hash=link.sha256.takeIf{it.isNotBlank()})},enabled=!loading){
                                            Text(link.name+" · "+solTr("预览引用","Preview source"))
                                        }
                                    }
                                    itemsIndexed(view.entries,key={i,e->e.sha256+"-"+i}){_,entry->SourceCard(entry,entry.manifest?.id?.let { state.hashes[it] },!loading){ beginInstall(entry) }}
                                }
                            }
                            else->item{
                                Text(solTr("把这段文字交给别的应用","Send text to another app"),style=MaterialTheme.typography.titleMedium)
                                Text(solTr("选择应用并确认内容。可返回文字的应用会先展示结果预览。","Choose a recipient and confirm the text. Review returned text before using it."))
                                Button(onClick={handoff=true}){Text(solTr("选择应用","Choose app"))}
                                HorizontalDivider(Modifier.padding(vertical=18.dp))
                                Text(solTr("让其他 AI 调用 Sol Next","Let other apps call Sol Next"),style=MaterialTheme.typography.titleMedium)
                                Text(solTr("从本机 API 取得地址和令牌，按需要启用服务。","Enable the local API when needed and copy its address and token."))
                                Button(onClick={incoming=true}){Text(solTr("管理 API 与 MCP","API and MCP"))}
                            }
                        }
                    }
                }
            }
        }
    }
    if(handoff)SolAppHandoffSheet(initial.argument,onDraft,{handoff=false})
    if(incoming)ai.sol.next.bridge.SolExternalApiSheet(app,dark){incoming=false}
    review?.let {v->
        AlertDialog(onDismissRequest={review=null},title={Text(v.title)},text={
            val pages=remember(v){LongTextPages(v.details)}
            LazyColumn(Modifier.heightIn(max=330.dp)){items(pages.count){SelectionContainer{Text(pages.page(it))}}}
        },confirmButton={Button(onClick={review=null;output="";work(v.commit)},enabled=!loading){Text(solTr("确认","Confirm"))}},
            dismissButton={TextButton(onClick={review=null}){Text(solTr("取消","Cancel"))}})
    }
}

@Composable private fun ExtensionLaunch(m:SolPluginManifest,enabled:Boolean,argument:String,draft:(String)->Unit,invoke:(SolHttpTool,String,String)->Unit) {
    var input by remember(m){mutableStateOf(argument)}
    var token by remember(m){mutableStateOf("")}
    OutlinedTextField(input,{input=it},label={Text(solTr("输入参数","Input"))},modifier=Modifier.fillMaxWidth(),maxLines=5)
    if(m.systemPromptRule.isNotBlank()){
        OutlinedButton(onClick={draft(listOf(m.systemPromptRule,input).filter{it.isNotBlank()}.joinToString("\n\n"))},enabled=enabled){
            Text(solTr("将完整技能带入草稿","Insert full skill in draft"))
        }
    }
    for(action in m.quickActions){
        TextButton(onClick={draft(action.prompt.replace("{{input}}",input))},enabled=enabled){Text(action.label)}
    }
    if(m.httpTools.isNotEmpty()) {
        OutlinedTextField(token,{token=it},label={Text(solTr("可选 Bearer 令牌 · 不保存","Optional bearer token · not saved"))},
            singleLine=true,visualTransformation=PasswordVisualTransformation(),modifier=Modifier.fillMaxWidth())
        for(tool in m.httpTools) {
            Text(tool.description.ifBlank{tool.endpoint},style=MaterialTheme.typography.bodySmall,maxLines=4)
            Button(onClick={invoke(tool,input,token);token=""},enabled=enabled && input.length<=16384){Text(tool.name+" · "+tool.method)}
        }
    }
}

@Composable private fun SourceCard(entry:SolPluginSources.Entry,previous:String?,ready:Boolean,install:()->Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(14.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) {
            Text(entry.name,style=MaterialTheme.typography.titleMedium,maxLines=2)
            Text(entry.format.name+" · "+(entry.manifest?.version ?: "—"))
            Text(entry.summary,maxLines=5)
            SelectionContainer{Text(entry.source+"\nSHA-256 "+entry.sha256,style=MaterialTheme.typography.bodySmall,maxLines=8)}
            entry.requirements.forEach{Text(it,maxLines=5)}
            entry.operations.take(12).forEach{Text(it.method+" "+it.path,maxLines=2)}
            entry.manifest?.let{ManifestViewer(it)}
            if(previous==entry.sha256)Text(solTr("来源文件未变化","Source unchanged"))
            if(entry.installable)Button(onClick=install,enabled=ready){
                Text(if(previous!=null)solTr("查看更新","Review update") else solTr("检查并安装","Review and install"))
            }
        }
    }
}

@Composable private fun ManifestViewer(m:SolPluginManifest) {
    var show by remember(m){mutableStateOf(false)}
    TextButton(onClick={show=true}){Text(solTr("查看完整清单","View manifest"))}
    val context=androidx.compose.ui.platform.LocalContext.current
    if(show)LongMessageReader(SolPluginPlazaSpec.toManifestJson(m),{ text ->
        val ok=text.length<=200000 && runCatching {
            checkNotNull(context.getSystemService(android.content.ClipboardManager::class.java))
                .setPrimaryClip(android.content.ClipData.newPlainText("manifest",text))
        }.isSuccess
        android.widget.Toast.makeText(context,if(ok)"已复制 / Copied" else "请使用导出 / Use Export",
            android.widget.Toast.LENGTH_SHORT).show()
    }){show=false}
}
