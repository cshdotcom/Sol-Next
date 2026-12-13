package ai.sol.next.bridge

import ai.sol.next.SolNextApp
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.*
import okhttp3.*

/** On-demand official plugin installer. No Git is needed for the 62 pinned local directory entries. */
class SolPluginCatalog(private val app:SolNextApp) {
    data class Item(val name:String,val category:String,val bytes:Long,val local:Boolean)
    private data class Plugin(val item:Item,val root:String,val entry:JsonObject,val files:List<SolPluginFiles.Spec>)
    private val document by lazy { Json.parseToJsonElement(app.assets.open("sol_plugins.json").bufferedReader().use { it.readText() }).jsonObject }
    private val revision by lazy { document.getValue("revision").jsonPrimitive.content.also { require(Regex("[0-9a-f]{40}").matches(it)) } }
    private val plugins:List<Plugin> by lazy {
        require(document.getValue("repository").jsonPrimitive.content=="openai/plugins")
        document.getValue("items").jsonArray.map { raw ->
            val o=raw.jsonObject
            val name=o.getValue("name").jsonPrimitive.content
            require(Regex("[a-z0-9][a-z0-9-]*").matches(name))
            val local=o.getValue("local").jsonPrimitive.boolean
            val root=o.getValue("root").jsonPrimitive.content
            val files=o.getValue("files").jsonArray.map { row -> val a=row.jsonArray
                SolPluginFiles.Spec(a[0].jsonPrimitive.content,a[1].jsonPrimitive.content,a[2].jsonPrimitive.long,a[3].jsonPrimitive.int==1)
            }
            if(local)require(root=="plugins/$name" && files.isNotEmpty())
            val size=o.getValue("bytes").jsonPrimitive.long
            require(size==files.sumOf { it.bytes })
            Plugin(Item(name,o.getValue("category").jsonPrimitive.content,size,local),root,o.getValue("entry").jsonObject,files)
        }.also { require(it.size==65 && it.map { p->p.item.name }.distinct().size==65) }
    }
    val items:List<Item> by lazy { plugins.map { it.item } }
    suspend fun install(name:String,onProgress:(String)->Unit={}):String=withContext(Dispatchers.IO) {
        val plugin=plugins.singleOrNull { it.item.name==name } ?: error("官方目录中没有该插件")
        if(!plugin.item.local) error("此官方条目引用外部 Git 仓库，需要 Git 支持；尚未安装。可在官方 CLI 市场流程中安装。")
        val owner=app.auth.account.value?.uid
        fun current()=check(app.auth.account.value?.uid==owner) { "账号已变化，插件安装已停止" }
        locks.computeIfAbsent(revision+"/"+name){Mutex()}.withLock {
            current()
            val base=File(app.noBackupFilesDir,"official-plugins/$revision")
            check(base.canonicalFile.toPath().startsWith(app.noBackupFilesDir.canonicalFile.toPath()))
            check(base.mkdirs() || base.isDirectory)
            val destination=SolPluginFiles.target(base,name)
            val alias="sol-openai-$name-${revision.take(12)}"
            val selector="$name@$alias"
            val extensions=SolCodexExtensions(app)
            // Official CLI list is local for this local marketplace. Verify only the tiny pinned
            // manifest of an already-installed version, not the whole plugin on every invocation.
            val listing=extensions.command(SolCodexExtensions.Op.PLUGIN_LIST,alias)
            if(listing.exitCode==0) {
                val records=runCatching { Json.parseToJsonElement(listing.output).jsonObject["installed"]?.jsonArray }.getOrNull().orEmpty()
                val entry=records.mapNotNull { it as? JsonObject }.firstOrNull {
                    it["pluginId"]?.jsonPrimitive?.contentOrNull==selector &&
                        it["installed"]?.jsonPrimitive?.booleanOrNull==true && it["enabled"]?.jsonPrimitive?.booleanOrNull==true
                }
                val version=entry?.get("version")?.jsonPrimitive?.contentOrNull
                val installedRoot=version?.let { extensions.installedPluginDirectory(alias,name,it) }
                val manifestSpec=plugin.files.single { it.path==".codex-plugin/plugin.json" }
                val installedVersion=if(installedRoot!=null && SolPluginFiles.verify(installedRoot,manifestSpec))
                    Json.parseToJsonElement(SolPluginFiles.target(installedRoot,manifestSpec.path).readText()).jsonObject["version"]?.jsonPrimitive?.contentOrNull
                    else null
                if(installedRoot!=null && installedVersion!=null && installedVersion==version) {
                    current()
                    withContext(Dispatchers.Main){onProgress("已安装锁定版本，可离线使用 · $name")}
                    return@withLock selector
                }
            }
            val marketplace=buildJsonObject {
                put("name",alias)
                put("interface",buildJsonObject { put("displayName","OpenAI · $name") })
                put("plugins",buildJsonArray { add(plugin.entry) })
            }.toString()
            val specs=plugin.files.map { it.copy(path=plugin.root+"/"+it.path) }
            val manifestRelative=".agents/plugins/marketplace.json"
            val cached=destination.isDirectory && specs.all { SolPluginFiles.verify(destination,it) } &&
                SolPluginFiles.target(destination,manifestRelative).takeIf { it.isFile }?.readText()==marketplace
            if(!cached) {
                val stage=SolPluginFiles.target(base,"$name.stage-${UUID.randomUUID()}")
                check(stage.mkdirs())
                try {
                    val completed=AtomicInteger()
                    withContext(Dispatchers.Main) { onProgress("正在下载官方插件 $name，共 ${specs.size} 个文件") }
                    coroutineScope {
                        specs.map { spec -> async {
                            permits.withPermit {
                                current();currentCoroutineContext().ensureActive()
                                val url=HttpUrl.Builder().scheme("https").host("raw.githubusercontent.com")
                                    .addPathSegment("openai").addPathSegment("plugins").addPathSegment(revision)
                                    .also { builder ->spec.path.split('/').forEach { builder.addPathSegment(it) } }.build()
                                val call=client.newCall(Request.Builder().url(url).header("Accept","application/octet-stream").build())
                                val cancellationWatcher=launch(start=CoroutineStart.UNDISPATCHED) {
                                    try { awaitCancellation() } finally { call.cancel() }
                                }
                                try {
                                val response=await(call)
                                response.use {
                                    check(it.isSuccessful && it.request.url.host=="raw.githubusercontent.com") { "官方下载失败 HTTP ${it.code}" }
                                    val body=it.body ?: error("官方下载内容为空")
                                    if(body.contentLength()>=0)check(body.contentLength()==spec.bytes) { "插件文件长度与锁定版本不一致" }
                                    val context=currentCoroutineContext()
                                    body.byteStream().use { input -> SolPluginFiles.write(stage,spec,input) { context.ensureActive() } }
                                }
                                } finally { cancellationWatcher.cancel() }
                                val count=completed.incrementAndGet()
                                if(count==specs.size || count%8==0) withContext(Dispatchers.Main) {onProgress("已校验 $count/${specs.size} · $name")}
                            }
                        } }.awaitAll()
                    }
                    current();currentCoroutineContext().ensureActive()
                    val manifest=SolPluginFiles.target(stage,manifestRelative)
                    check(manifest.parentFile.mkdirs() || manifest.parentFile.isDirectory)
                    manifest.writeText(marketplace)
                    check(specs.all { SolPluginFiles.verify(stage,it) })
                    if(destination.exists())SolPluginFiles.removeTree(destination)
                    Files.move(stage.toPath(),destination.toPath(),StandardCopyOption.ATOMIC_MOVE)
                } finally { SolPluginFiles.removeTree(stage) }
            } else withContext(Dispatchers.Main){onProgress("已核验本地缓存 · $name")}
            current();currentCoroutineContext().ensureActive()
            withContext(Dispatchers.Main){onProgress("交给官方 CLI 注册本地市场")}
            val added=extensions.command(SolCodexExtensions.Op.MARKETPLACE_ADD,destination.absolutePath,confirmed=true)
            check(added.exitCode==0) { "官方市场注册未完成：${added.output.take(1500)}" }
            current()
            val installed=extensions.command(SolCodexExtensions.Op.PLUGIN_ADD,selector,confirmed=true)
            check(installed.exitCode==0) { "官方插件安装未完成：${installed.output.take(1500)}" }
            withContext(Dispatchers.Main){onProgress("官方 CLI 已安装 $selector")}
            selector
        }
    }
    private suspend fun await(call:Call):Response=suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(object:Callback {
            override fun onFailure(call:Call,e:IOException) { if(cont.isActive)cont.resumeWith(Result.failure(e)) }
            override fun onResponse(call:Call,response:Response) {
                cont.resume(response) { _,value,_->value.close() }
            }
        })
    }
    companion object {
        private val permits=Semaphore(3)
        private val locks=ConcurrentHashMap<String,Mutex>()
        private val client=OkHttpClient.Builder().connectTimeout(20,TimeUnit.SECONDS).readTimeout(45,TimeUnit.SECONDS)
            .callTimeout(120,TimeUnit.SECONDS).followRedirects(false).followSslRedirects(false).build()
    }
}
