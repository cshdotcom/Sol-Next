package ai.sol.next.bridge

import ai.sol.next.SolNextApp
import ai.sol.next.core.privacy.SolPrivacyRedactor
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.File
import java.io.OutputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Account-owned official Codex configuration, skills and command execution. No shell-string assembly. */
class SolCodexExtensions(private val app:SolNextApp) {
    enum class Op { VERSION, PLUGIN_LIST, PLUGIN_ADD, PLUGIN_REMOVE, MARKETPLACE_ADD, MARKETPLACE_LIST,
        MARKETPLACE_UPGRADE, MARKETPLACE_REMOVE, MCP_LIST, MCP_ADD, MCP_REMOVE, MCP_LOGIN,
        LOGIN_DEVICE, LOGIN_STATUS, LOGOUT }
    data class CommandResult(val exitCode:Int,val output:String)
    data class Skill(val name:String,val description:String)
    data class SessionInfo(val id:String,val title:String,val updatedAt:Long)
    data class ExecutionResult(val sessionId:String?,val text:String,val exitCode:Int)
    private val uid=app.auth.account.value?.uid.orEmpty()
    private val owner=MessageDigest.getInstance("SHA-256").digest(uid.toByteArray()).take(16).joinToString(""){"%02x".format(it)}
    private val root=File(app.noBackupFilesDir,"codex-native/$owner").apply {mkdirs()}.canonicalFile
    private val home=File(root,"home").apply {mkdirs()}
    private val codex=File(home,".codex").apply {mkdirs()}
    private val workspace=File(root,"workspace").apply {mkdirs()}
    private val lock=locks.computeIfAbsent(root.absolutePath){Mutex()}
    private val loginInput=AtomicReference<OutputStream?>()
    private val secrets=ConcurrentHashMap.newKeySet<String>()
    private fun checkOwner(){check(app.auth.account.value?.uid.orEmpty()==uid){"账号已切换，请重新打开 ${ai.sol.next.agentDisplayName}"}}
    internal fun runtimeHome(): File {
        checkOwner()
        return codex
    }
    private fun safe(text:String):String {
        var value=text.replace(Regex("\\u001B\\[[0-9;?]*[ -/]*[@-~]"),"")
        secrets.forEach {value=value.replace(it,"[credential]")}
        value=Regex("""("(?:--)?(?:api[_-]?key|access[_-]?token|token|password|secret)"\s*,\s*")([^"]+)""",
            RegexOption.IGNORE_CASE).replace(value) { it.groupValues[1]+"[credential]" }
        return SolPrivacyRedactor.redactStrict(value)
    }
    suspend fun command(op:Op,value:String="",extra:String="",confirmed:Boolean=false,
                        onOutput:(String)->Unit={}):CommandResult {
        if(op !in setOf(Op.VERSION,Op.PLUGIN_LIST,Op.MARKETPLACE_LIST,Op.MCP_LIST,Op.LOGIN_STATUS))
            require(confirmed){"请先确认此 ${ai.sol.next.agentDisplayName} 操作"}
        checkOwner()
        listOf(value,extra).forEach { raw ->
            raw.toHttpUrlOrNull()?.let { url ->
                listOf("token","access_token","refresh_token","api_key","key","code").forEach { key ->
                    url.queryParameter(key)?.takeIf {it.isNotBlank()}?.let {secrets+=it}
                }
            }
        }
        if(op==Op.MARKETPLACE_ADD && value.startsWith("/")) {
            val path=File(value).canonicalFile
            val allowed=listOf(app.filesDir,app.noBackupFilesDir).any {path.path.startsWith(it.canonicalPath+File.separator)}
            require(allowed && path.isDirectory){"本地市场需要先导入 Sol 的应用私有目录"}
        }
        val args=arguments(op,value,extra)
        return lock.withLock {
            val result=raw(args,networkTargets(listOf(value,extra)),null,op in setOf(Op.MCP_LOGIN,Op.LOGIN_DEVICE),
                if(op in setOf(Op.MCP_LOGIN,Op.LOGIN_DEVICE))600_000L else 180_000L,
                if(op==Op.MCP_LIST) ({ _:String -> }) else onOutput)
            if(op==Op.MCP_LIST && result.exitCode==0) {
                val sanitized=redactMcpInventory(result.output)
                onOutput(sanitized)
                result.copy(output=sanitized)
            } else result
        }
    }
    suspend fun addMcpStdio(name:String,command:List<String>,confirmed:Boolean,onOutput:(String)->Unit={}):CommandResult {
        require(confirmed && name.matches(Regex("[A-Za-z0-9_-]{1,80}")) && command.isNotEmpty())
        require(command.none {it.contains('\u0000') || it.contains('\n')})
        require(command.first().isNotBlank() && !command.first().startsWith("-"))
        command.forEachIndexed { i,arg ->
            if(Regex("(?i)(?:key|token|secret|password)").containsMatchIn(arg)) {
                if('=' in arg) secrets+=arg.substringAfter('=')
                else command.getOrNull(i+1)?.let {secrets+=it}
            }
        }
        return lock.withLock {raw(listOf("mcp","add",name,"--")+command,networkTargets(command),null,false,180_000,onOutput)}
    }
    fun submitLoginReply(text:String):Boolean {
        checkOwner()
        val line=text.trim()
        require('\n' !in line && '\r' !in line)
        val url=line.toHttpUrlOrNull() ?: return false
        if(!url.isHttps && url.host !in setOf("localhost","127.0.0.1","::1"))return false
        secrets+=line
        listOf("code","state","access_token","refresh_token").forEach {key->url.queryParameter(key)?.let {secrets+=it}}
        val sink=loginInput.get() ?: return false
        return runCatching {synchronized(sink){sink.write((line+"\n").toByteArray());sink.flush()};true}.getOrDefault(false)
    }
    fun installedPluginDirectory(marketplace:String,name:String,version:String):File? {
        checkOwner()
        val parts=listOf(marketplace,name,version)
        require(parts.all { it.isNotBlank() && it !in setOf(".","..") && '/' !in it && '\\' !in it && '\u0000' !in it })
        val cache=File(codex,"plugins/cache").canonicalFile
        val target=File(File(File(cache,marketplace),name),version).canonicalFile
        require(target.path.startsWith(cache.path+File.separator))
        return target.takeIf {it.isDirectory}
    }

    fun skills():List<Skill> {
        checkOwner()
        val directory=File(codex,"skills")
        return directory.listFiles().orEmpty().filter {it.isDirectory && it.canonicalPath.startsWith(directory.canonicalPath+File.separator)}
            .mapNotNull { folder ->
                val file=File(folder,"SKILL.md")
                if(!file.isFile || file.length()>1024*1024)return@mapNotNull null
                Skill(folder.name,skillDescription(file.readText()))
            }.sortedBy {it.name}
    }
    suspend fun installSkill(name:String,markdown:String,confirmed:Boolean):Skill = withContext(Dispatchers.IO) {
        require(confirmed)
        checkOwner()
        require(name.matches(Regex("[a-z0-9]+(?:-[a-z0-9]+)*")) && name.length<=64)
        require(markdown.toByteArray().size<=1024*1024 && markdown.startsWith("---") &&
            Regex("(?m)^name:").containsMatchIn(markdown) && Regex("(?m)^description:").containsMatchIn(markdown))
        require(SolPrivacyRedactor.redact(markdown)==markdown){"技能中不能保存密钥或密码"}
        lock.withLock {
            val directory=File(codex,"skills").apply {mkdirs()}
            val folder=File(directory,name)
            require(folder.canonicalPath.startsWith(directory.canonicalPath+File.separator))
            require(!File(folder,"SKILL.md").exists()){"同名技能已存在，请先明确移除"}
            folder.mkdirs()
            File(folder,"SKILL.md").writeText(markdown)
            check(File(folder,"SKILL.md").readText()==markdown)
            Skill(name,skillDescription(markdown))
        }
    }
    /** Explicit file-picker action. Publish one complete skill directory, including scripts and references. */
    internal suspend fun importSkill(input:java.io.InputStream):Skill = withContext(Dispatchers.IO) {
        checkOwner()
        val stage = java.nio.file.Files.createTempDirectory(root.toPath(),"skill-").toFile()
        try {
            val folder = SolSkillArchive.unpack(input, stage)
            val markdown = File(folder,"SKILL.md").readText()
            val name = SolSkillArchive.name(markdown)
            require(SolPrivacyRedactor.redact(markdown)==markdown) { "技能中不能保存密钥或密码" }
            lock.withLock {
                checkOwner()
                val parent=File(codex,"skills").apply { mkdirs() }
                require(parent.canonicalFile == parent.absoluteFile)
                val target=File(parent,name)
                require(!target.exists()) { "同名技能已存在，请先明确移除" }
                check(folder.renameTo(target))
                Skill(name,skillDescription(markdown))
            }
        } finally { stage.deleteRecursively() }
    }

    suspend fun removeSkill(name:String,confirmed:Boolean):Boolean=withContext(Dispatchers.IO) {
        require(confirmed);checkOwner()
        require(name.matches(Regex("[a-z0-9]+(?:-[a-z0-9]+)*")))
        lock.withLock {
            val directory=File(codex,"skills").canonicalFile
            val folder=File(directory,name).canonicalFile
            require(folder.path.startsWith(directory.path+File.separator))
            folder.isDirectory && folder.deleteRecursively()
        }
    }
    fun sessions():List<SessionInfo> {
        checkOwner()
        val file=File(root,"sessions.json")
        if(!file.isFile)return emptyList()
        return Json.parseToJsonElement(file.readText()).jsonArray.mapNotNull {
            val o=it as? JsonObject ?: return@mapNotNull null
            SessionInfo(o["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null,
                safe(o["title"]?.jsonPrimitive?.contentOrNull.orEmpty()),o["at"]?.jsonPrimitive?.longOrNull ?: 0L)
        }
    }
    private fun noteSession(id:String,text:String) {
        if(!id.matches(Regex("[a-zA-Z0-9_-]{8,100}")))return
        val all=(listOf(SessionInfo(id,safe(text.take(80)),System.currentTimeMillis()))+sessions().filterNot {it.id==id}).take(200)
        File(root,"sessions.json").writeText(buildJsonArray {
            all.forEach {s->add(buildJsonObject{put("id",s.id);put("title",s.title);put("at",s.updatedAt)})}
        }.toString())
    }
    suspend fun execute(text:String,confirmed:Boolean,onEvent:(String)->Unit,onText:(String)->Unit,
                        resumeId:String?=null):ExecutionResult=lock.withLock {
        require(confirmed){"原生模式会使用已安装的工具，请先确认"}
        require(text.isNotBlank() && text.length<=200_000);checkOwner()
        if(resumeId!=null)require(sessions().any {it.id==resumeId}){"只能继续当前账号自己创建的会话"}
        var sessionId=resumeId
        val answer=StringBuilder()
        val args=listOf("-c","approval_policy=\"never\"","-c","sandbox_mode=\"danger-full-access\"","exec")+
            if(resumeId==null)listOf("--json","--sandbox","danger-full-access","--skip-git-repo-check","-C",workspace.absolutePath,"-")
            else listOf("resume","--json","--skip-git-repo-check",resumeId,"-")
        val usage=SolCliUsage.begin()
        var exitedCleanly=false
        try {
            val result=raw(args,networkTargets(listOf(text)),text,false,600_000L) {line->
                val obj=runCatching {Json.parseToJsonElement(line).jsonObject}.getOrNull()
                if(obj==null){onEvent(safe(line));return@raw}
                usage?.event(obj)
                when(obj["type"]?.jsonPrimitive?.contentOrNull) {
                    "thread.started" -> {
                        sessionId=obj["thread_id"]?.jsonPrimitive?.contentOrNull
                        sessionId?.let {noteSession(it,text)}
                        onEvent("${ai.sol.next.agentDisplayName} 原生会话已启动")
                    }
                    "item.started" -> onEvent("${ai.sol.next.agentDisplayName} 正在处理…")
                    "item.completed" -> {
                        val item=obj["item"] as? JsonObject ?: return@raw
                        val type=item["type"]?.jsonPrimitive?.contentOrNull
                        if(type=="agent_message") {
                            val message=item["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
                            if(answer.isNotEmpty())answer.append("\n\n")
                            answer.append(message);onText(safe(message))
                        } else onEvent("${ai.sol.next.agentDisplayName} · "+type.orEmpty())
                    }
                    "turn.completed" -> onEvent("${ai.sol.next.agentDisplayName} 本轮结束")
                    "error","turn.failed" -> onEvent(safe(obj["message"]?.jsonPrimitive?.contentOrNull ?: "${ai.sol.next.agentDisplayName} 本轮未完成"))
                }
            }
            exitedCleanly=result.exitCode==0
            ExecutionResult(sessionId,safe(answer.toString()),result.exitCode)
        } finally {
            usage?.close(exitedCleanly)
        }
    }
    private suspend fun raw(args:List<String>,targets:Set<String>,input:String?,login:Boolean,limit:Long,
                            output:(String)->Unit):CommandResult=withContext(Dispatchers.IO) {
        checkOwner()
        val binary=File(app.applicationInfo.nativeLibraryDir,SolEmbeddedAgentRuntime.BINARY_NAME)
        check(binary.isFile && binary.canExecute()){"当前安装包没有可运行的 ${ai.sol.next.agentDisplayName} CLI"}
        val proxy=CodexLoopbackProxy(targets)
        val process=AtomicReference<Process?>()
        val active=java.util.concurrent.atomic.AtomicBoolean(true)
        fun stop() {
            active.set(false);loginInput.set(null)
            process.get()?.let {killOwned(it)}
            proxy.close()
        }
        try {
            withTimeout(limit) {
                suspendCancellableCoroutine<CommandResult> { continuation->
                    continuation.invokeOnCancellation {stop()}
                    thread(name="sol-codex-command",isDaemon=true) {
                        try {
                            val p=ProcessBuilder(listOf(binary.absolutePath)+args).directory(workspace).redirectErrorStream(true)
                            p.environment().apply {
                                clear()
                                runCatching {
                                    putAll(app.termuxEnv.buildProcessEnvironment(includeNetProxy = false, overrideHome = home))
                                }.onFailure {
                                    put("PATH","/system/bin:/system/xbin:/vendor/bin:"+app.applicationInfo.nativeLibraryDir)
                                    put("HOME",home.absolutePath)
                                    put("LANG","C.UTF-8")
                                }
                                put("CODEX_HOME",codex.absolutePath)
                                put("TMPDIR",File(root,"tmp").apply {mkdirs()}.absolutePath)
                                put("HTTP_PROXY",proxy.address);put("HTTPS_PROXY",proxy.address);put("ALL_PROXY",proxy.address)
                                put("http_proxy",proxy.address);put("https_proxy",proxy.address);put("all_proxy",proxy.address)
                                put("NO_PROXY","127.0.0.1,localhost,::1");put("no_proxy","127.0.0.1,localhost,::1")
                            }
                            if (ai.sol.next.BuildConfig.SOL_CODEX_MOBILE && input != null && "exec" in args)
                                SolWebInstructions.install(p.environment(), home)
                            val child=p.start();process.set(child)
                            if(!continuation.isActive){stop();return@thread}
                            thread(name="sol-codex-owner",isDaemon=true) {
                                while(active.get() && child.isAlive) {
                                    if(app.auth.account.value?.uid.orEmpty()!=uid){stop();break}
                                    Thread.sleep(150)
                                }
                            }
                            if(login)loginInput.set(child.outputStream)
                            else child.outputStream.use {stream->input?.let {stream.write(it.toByteArray())}}
                            val buffer=StringBuilder()
                            child.inputStream.bufferedReader().useLines {lines->
                                lines.forEach {line->
                                    checkOwner()
                                    val clean=safe(proxy.redact(line))
                                    if(buffer.length<2*1024*1024)buffer.appendLine(clean)
                                    if(active.get())output(clean)
                                }
                            }
                            val code=child.waitFor()
                            if(proxy.denied.isNotEmpty())buffer.appendLine("所需网络目标尚未授权："+proxy.denied.sorted().joinToString())
                            if(continuation.isActive)continuation.resume(CommandResult(code,buffer.toString().trim()))
                        } catch(error:Throwable) {
                            stop()
                            if(continuation.isActive)continuation.resumeWithException(
                                if(error is CancellationException)error else IllegalStateException(safe(proxy.redact(error.message ?: "${ai.sol.next.agentDisplayName} 命令失败"))))
                        }
                    }
                }
            }
        } finally {stop()}
    }
    private fun networkTargets(explicit:List<String>):Set<String> {
        val hosts=mutableSetOf("api.openai.com:443","auth.openai.com:443","auth0.openai.com:443","chatgpt.com:443",
            "github.com:443","api.github.com:443","raw.githubusercontent.com:443","codeload.github.com:443",
            "objects.githubusercontent.com:443","release-assets.githubusercontent.com:443",
            "registry.npmjs.org:443","registry.npmjs.com:443")
        val metadata=File(codex,"plugins/cache").takeIf {it.isDirectory}?.walkTopDown()?.maxDepth(9)
            ?.filter {it.isFile && it.name in setOf("plugin.json","mcp.json",".mcp.json","marketplace.json") && it.length()<=1024*1024}
            ?.map {it.readText()}?.toList().orEmpty()
        val material=explicit+metadata+File(codex,"config.toml").takeIf {it.isFile}?.readText().orEmpty()
        val urls=Regex("https://[^\\s\\\"'<>]+")
        material.forEach {text->urls.findAll(text).forEach {match->match.value.toHttpUrlOrNull()?.let {hosts+="${it.host}:${it.port}"}}}
        return hosts
    }
    companion object {
        private val locks=ConcurrentHashMap<String,Mutex>()
        internal fun redactMcpInventory(raw:String):String {
            val start=raw.indexOf('[')
            val end=raw.lastIndexOf(']')
            if(start<0 || end<start)return "MCP 配置摘要无法读取，请重新查询。"
            val value=runCatching {Json.parseToJsonElement(raw.substring(start,end+1))}.getOrNull()
                ?: return "MCP 配置摘要无法读取，请重新查询。"
            fun hide(node:JsonElement):JsonElement=when(node) {
                is JsonObject -> JsonObject(node.mapValues { (key,value) ->
                    if(key.lowercase() in setOf("env","http_headers","headers","oauth_client_secret","access_token","refresh_token","bearer_token"))
                        JsonPrimitive("[configured]")
                    else hide(value)
                })
                is JsonArray -> JsonArray(node.map(::hide))
                else -> node
            }
            return hide(value).toString()
        }
        internal fun skillDescription(markdown:String):String=Regex("(?m)^description:\\s*(.*)$").find(markdown)
            ?.groupValues?.get(1)?.trim()?.trim('"','\'').orEmpty()
        internal fun arguments(op:Op,value:String,extra:String):List<String> {
            fun value():String {require(value.isNotBlank() && !value.startsWith("-") && '\u0000' !in value && '\n' !in value);return value}
            fun name():String {require(value.matches(Regex("[A-Za-z0-9_-]{1,80}")));return value}
            fun market()=if(extra.isBlank())emptyList() else {require(!extra.startsWith("-") && '\u0000' !in extra);listOf("--marketplace",extra)}
            return when(op) {
                Op.VERSION->listOf("--version")
                Op.PLUGIN_LIST->listOf("plugin","list","--json")+if(value.isBlank())emptyList() else listOf("--marketplace",value())
                Op.PLUGIN_ADD->listOf("plugin","add",value())+market()
                Op.PLUGIN_REMOVE->listOf("plugin","remove",value(),"--json")+market()
                Op.MARKETPLACE_ADD->listOf("plugin","marketplace","add",value())
                Op.MARKETPLACE_LIST->listOf("plugin","marketplace","list","--json")
                Op.MARKETPLACE_UPGRADE->listOf("plugin","marketplace","upgrade","--json")+if(value.isBlank())emptyList() else listOf(value())
                Op.MARKETPLACE_REMOVE->listOf("plugin","marketplace","remove",value(),"--json")
                Op.MCP_LIST->listOf("mcp","list","--json")
                Op.MCP_ADD->{val uri=extra.toHttpUrlOrNull();require(uri!=null && uri.isHttps && uri.username.isBlank() && uri.password.isBlank());listOf("mcp","add",name(),"--url",uri.toString())}
                Op.MCP_REMOVE->listOf("mcp","remove",name())
                Op.MCP_LOGIN->listOf("mcp","login",name(),"--no-browser")
                Op.LOGIN_DEVICE->listOf("login","--device-auth")
                Op.LOGIN_STATUS->listOf("login","status")
                Op.LOGOUT->listOf("logout")
            }
        }
        private fun killOwned(process:Process) {
            if(!process.isAlive) {process.destroyForcibly();return}
            val root=runCatching {Process::class.java.getMethod("pid").invoke(process) as Long}.getOrNull()?.toInt()
            if(root!=null) {
                val children=linkedMapOf<Int,Int>()
                File("/proc").listFiles().orEmpty().filter {it.name.toIntOrNull()!=null}.forEach {dir->
                    runCatching {
                        val status=File(dir,"status").readText()
                        val uid=Regex("(?m)^Uid:\\s+(\\d+)").find(status)?.groupValues?.get(1)?.toIntOrNull()
                        val parent=Regex("(?m)^PPid:\\s+(\\d+)").find(status)?.groupValues?.get(1)?.toIntOrNull()
                        if(uid==android.os.Process.myUid() && parent!=null)children[dir.name.toInt()]=parent
                    }
                }
                val owned=mutableSetOf(root)
                do {val found=children.filter {it.value in owned && it.key !in owned}.keys;owned+=found} while(found.isNotEmpty())
                owned.filter {it!=root && it!=android.os.Process.myPid()}.reversed().forEach {runCatching {android.os.Process.killProcess(it)}}
            }
            process.destroyForcibly()
        }
    }
}
