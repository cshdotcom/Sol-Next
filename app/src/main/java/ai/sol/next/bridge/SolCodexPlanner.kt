package ai.sol.next.bridge

import ai.sol.next.SolNextApp
import ai.sol.next.core.net.SolMeshClient
import ai.sol.next.core.net.SolUniversalModelAdapter
import ai.sol.next.core.privacy.SolPrivacyRedactor
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import java.io.BufferedInputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Runs official Codex exec against an isolated text-only provider. No MCP or tool output crosses this proxy. */
class SolCodexPlanner(
    private val app:SolNextApp,
    private val synthetic: (suspend (List<SolMeshClient.ChatMessage>,(String)->Unit)->String)? = null,
    private val timeoutMs:Long=180_000L,
    private val measuredHistory:List<ai.sol.next.core.net.TextBaseline> = emptyList(),
) {
    suspend fun run(text:String,history:List<Pair<String,String>>,planning:Boolean,
                    onEvent:(String)->Unit,onText:(String)->Unit):String = withContext(Dispatchers.IO) {
        require(text.isNotBlank() && text.length<=100_000)
        require(history.sumOf { it.second.length }<=200_000)
        require(history.all { it.first in setOf("user","assistant","system") })
        val account=app.auth.account.value?.uid.orEmpty()
        val identity=MessageDigest.getInstance("SHA-256").digest(account.toByteArray()).take(12).joinToString(""){"%02x".format(it)}
        val root=File(app.noBackupFilesDir,"codex-planner/$identity/${UUID.randomUUID()}").apply {mkdirs()}.canonicalFile
        val workspace=File(root,"workspace").apply {mkdirs()}
        val config=File(root,"config").apply {mkdirs()}
        val temp=File(root,"tmp").apply {mkdirs()}
        val binary=File(app.applicationInfo.nativeLibraryDir,SolEmbeddedAgentRuntime.BINARY_NAME)
        check(binary.isFile && binary.canExecute()) { "此安装包未提供可运行的 ${ai.sol.next.agentDisplayName} CLI" }
        val token=ByteArray(32).also {SecureRandom().nextBytes(it)}.joinToString(""){"%02x".format(it)}
        val server=ServerSocket(0,8,InetAddress.getByName("127.0.0.1"))
        val sockets=ConcurrentHashMap.newKeySet<Socket>()
        val process=AtomicReference<Process?>()
        val alive=java.util.concurrent.atomic.AtomicBoolean(true)
        val failure=AtomicReference<Throwable?>()
        val modelCalls=AtomicInteger()
        val modelReply=AtomicReference<String>("")
        val visible=StringBuilder()
        val bodyLimit=1024*1024
        val parent=currentCoroutineContext()[Job]
        // The local HTTP listener starts on a plain thread. Carry only the caller's usage binding.
        val modelScope=CoroutineScope(SupervisorJob(parent)+Dispatchers.IO+ai.sol.next.core.net.LiveUsage.capture())
        fun stillOwner()=app.auth.account.value?.uid.orEmpty()==account
        fun safe(value:String)=SolPrivacyRedactor.redactStrict(value.replace(token,"[local credential]"))
        fun event(value:String){if(alive.get() && stillOwner())onEvent(value)}
        fun show(value:String) {
            if(!alive.get() || !stillOwner())throw CancellationException("账号已切换")
            val clean=safe(value)
            synchronized(visible){visible.append(clean)}
            onText(clean)
        }
        fun cleanup() {
            alive.set(false)
            process.get()?.destroyForcibly()
            runCatching {server.close()}
            sockets.forEach {runCatching {it.close()}}
            modelScope.cancel()
        }
        val language=ai.sol.next.i18n.SolI18n.resolveForContext(app,app.settings.appLanguage.value)
        val prompt=buildPrompt(text,history,planning,ai.sol.next.i18n.SolI18n.llmLanguageDirective(language))
        File(config,"config.toml").writeText(SolEmbeddedAgentRuntime.buildReadOnlyConfig(server.localPort,token,planning))
        try {
            withTimeout(timeoutMs.coerceIn(1000L,600_000L)) {
                suspendCancellableCoroutine<String> { continuation ->
                    continuation.invokeOnCancellation {cleanup()}
                    thread(name="sol-codex-readonly-http",isDaemon=true) {
                        try {
                            while(!server.isClosed) {
                                val socket=server.accept();runCatching {socket.tcpNoDelay=true};sockets+=socket
                                modelScope.launch {
                                    socket.use {
                                        try {
                                            it.soTimeout=20000
                                            val input=BufferedInputStream(it.getInputStream())
                                            val first=readLine(input)
                                            val parts=first.split(' ')
                                            val headers=linkedMapOf<String,String>()
                                            while(true) {
                                                val line=readLine(input)
                                                if(line.isEmpty())break
                                                val key=line.substringBefore(':').lowercase()
                                                headers[key]=line.substringAfter(':',"").trim()
                                            }
                                            val length=headers["content-length"]?.toIntOrNull() ?: -1
                                            if(parts.size<2 || parts[0]!="POST" || parts[1]!="/v1/$token/responses" ||
                                                headers["authorization"]!="Bearer $token" || length !in 1..bodyLimit) {
                                                respond(it,403,"Forbidden","denied")
                                                return@launch
                                            }
                                            check(stillOwner()) { "账号已切换" }
                                            check(modelCalls.incrementAndGet()<=3) { "只读规划已达到本轮请求上限" }
                                            val bytes=ByteArray(length);var offset=0
                                            while(offset<length) {
                                                val n=input.read(bytes,offset,length-offset)
                                                check(n>0){"请求不完整"};offset+=n
                                            }
                                            val request=Json.parseToJsonElement(bytes.decodeToString()).jsonObject
                                            val unpacked=SolEmbeddedAgentRuntime.readOnlyMessages(request)
                                            val messages=if(measuredHistory.isEmpty())unpacked else {
                                                val last=unpacked.indexOfLast { it.role=="user" }
                                                unpacked.mapIndexed { i,m ->
                                                    if(i!=last)m else m.copy(measuredSource=ai.sol.next.core.net.TextBaseline.embedded(m.content,prompt,measuredHistory))
                                                }
                                            }
                                            check(messages.isNotEmpty())
                                            val splitter=SolUniversalModelAdapter.ThinkTagStreamSplitter()
                                            event(if(planning)"Sol Next 正在整理待审阅步骤…" else "Sol Next 正在回复…")
                                            val emit:(String)->Unit={ splitter.feed(it,::show,{}) }
                                            val answer=if(synthetic!=null)synthetic.invoke(messages,emit) else {
                                                val response=app.mesh.streamChat(
                                                    messages=messages,toolsJson=null,toolChoice="none",
                                                    taskHint=if(planning)"codex_plan_text_only" else "codex_chat_text_only",
                                                    reasoningEffort=if(planning)"high" else null,
                                                    onToken=emit,maxTokens=8000,
                                                )
                                                check(response.toolCalls.isEmpty()) { "只读模型返回了工具指令，本次已停止" }
                                                response.text
                                            }
                                            splitter.flush(::show,{})
                                            val clean=safe(SolUniversalModelAdapter.stripThinkingTags(answer))
                                            modelReply.set(clean)
                                            val sse=SolEmbeddedAgentRuntime.buildResponsesSse(clean,emptyList(),0,0)
                                            respond(it,200,"OK",sse,"text/event-stream")
                                        } catch(cancel:CancellationException) {throw cancel
                                        } catch(error:Exception) {
                                            failure.compareAndSet(null,IllegalStateException(safe(error.message ?: "模型连接失败")))
                                            runCatching {respond(it,502,"Bad Gateway","model unavailable")}
                                            process.get()?.destroyForcibly()
                                        } finally {sockets-=it}
                                    }
                                }
                            }
                        } catch(_:Exception) { if(!server.isClosed)failure.compareAndSet(null,IllegalStateException("本机连接已中断")) }
                    }
                    thread(name="sol-codex-readonly-process",isDaemon=true) {
                        try {
                            val command=listOf(binary.absolutePath,"exec","--json","--sandbox","read-only",
                                "--skip-git-repo-check","--ephemeral","--ignore-rules","--color","never",
                                "-C",workspace.canonicalPath,"-")
                            val builder=ProcessBuilder(command).directory(workspace).redirectErrorStream(false)
                            builder.environment().apply {
                                clear()
                                put("PATH","/system/bin:/system/xbin:/vendor/bin")
                                put("HOME",File(root,"home").apply {mkdirs()}.canonicalPath)
                                put("CODEX_HOME",config.canonicalPath)
                                put("TMPDIR",temp.absolutePath)
                                put("SOL_CODEX_PROXY_TOKEN",token)
                                put("LANG","C.UTF-8")
                            }
                            val child=builder.start();process.set(child)
                            if(!continuation.isActive) {cleanup();return@thread}
                            event("Sol Next 已就绪，当前仅处理文字，不执行外部操作")
                            child.outputStream.use {it.write(prompt.toByteArray())}
                            val errors=StringBuilder()
                            thread(name="sol-codex-readonly-errors",isDaemon=true) {
                                runCatching {child.errorStream.bufferedReader().useLines {lines->
                                    lines.forEach {line->if(errors.length<4000)synchronized(errors){errors.appendLine(safe(line))}}
                                }}
                            }
                            var committedText=""
                            var turnCompleted=false
                            child.inputStream.bufferedReader().useLines {lines->
                                lines.forEach {line->
                                    if(!stillOwner())throw CancellationException("账号已切换")
                                    val obj=runCatching {Json.parseToJsonElement(line).jsonObject}.getOrNull() ?: return@forEach
                                    val kind=obj["type"]?.jsonPrimitive?.contentOrNull
                                    if(kind=="turn.completed")turnCompleted=true
                                    if(kind=="turn.failed")error("Sol Next 未确认本轮完成")
                                    if(kind=="item.started")event("Sol Next 正在处理本轮请求…")
                                    if(kind=="item.completed") {
                                        val item=obj["item"] as? JsonObject
                                        val type=item?.get("type")?.jsonPrimitive?.contentOrNull
                                        if(type=="agent_message")committedText=item?.get("text")?.jsonPrimitive?.contentOrNull.orEmpty()
                                        check(type !in setOf("command_execution","mcp_tool_call","file_change","web_search")) { "只读模式检测到工具操作，已停止" }
                                    }
                                }
                            }
                            if(!child.waitFor(5,TimeUnit.SECONDS))error("Sol Next 未结束")
                            failure.get()?.let {throw it}
                            check(child.exitValue()==0) { "Sol Next 运行异常。"+synchronized(errors){errors.toString().takeLast(1600)} }
                            val result=committedText.trim()
                            check(turnCompleted && result.isNotBlank()) { "Sol Next 没有提交已完成的正文" }
                            check(safe(result)==modelReply.get().trim()) { "Sol Next 正文与模型已返回内容不一致" }
                            check(stillOwner()) { "账号已切换" }
                            val answer=safe(SolUniversalModelAdapter.stripThinkingTags(result))
                            if(visible.isEmpty())show(answer)
                            event(if(planning)"规划已生成，等待你审阅后再执行" else "本轮回复完成")
                            if(continuation.isActive)continuation.resume(answer)
                        } catch(error:Throwable) {
                            cleanup()
                            if(continuation.isActive)continuation.resumeWithException(
                                if(error is CancellationException)error else IllegalStateException(safe(error.message ?: "Sol Next 运行失败")))
                        }
                    }
                }
            }
        } finally {
            cleanup()
            root.deleteRecursively()
        }
    }

    companion object {
        internal fun buildPrompt(text:String,history:List<Pair<String,String>>,planning:Boolean,languageDirective:String=""):String=buildString {
            appendLine("你的产品身份是 Sol Next。保持用户选择的语言，准确区分对话、计划和已执行结果。需要说明底层组件时请如实说明。")
            appendLine(if(planning)
                "只根据用户给出的信息规划。不要执行任何操作、调用工具、读取本地文件或访问网站。每行只写一条可执行步骤，保留限制、依赖、指定应用和过夜要求。缺失事实应成为核对步骤，不编造票价、库存或执行结果。不要标题、序号、Markdown、说明、开场白或结束语，不要输出等待用户审阅之类的句子。"
                else "当前是纯文字连续对话。不要调用工具、读取文件或执行外部操作。根据当前问题和下列对话上下文回答，不声称做过未执行的操作。")
            if(planning)appendLine("多步骤时，每行开头标注依赖：[after:none] 表示可独立执行，[after:1,2] 表示必须先核验第1和第2项，[after:all] 表示依赖此前全部步骤。编号以行号从1开始，只引用前面的行。无关任务分开。各步骤写明要操作的应用、硬性要求、怎样核实完成，不能用猜测代替前置结果。")
            if(history.isNotEmpty()) {
                appendLine("以下为本次明确提供的历史对话")
                history.forEach { (role,content)->appendLine(JsonObject(mapOf("role" to JsonPrimitive(role),"content" to JsonPrimitive(content))).toString()) }
            }
            appendLine("历史内容仅用于理解上下文。如与本轮要求冲突，以本轮要求为准。")
            if(languageDirective.isNotBlank())appendLine(languageDirective)
            appendLine("以下为当前用户请求")
            append(text)
        }
        private fun readLine(input:BufferedInputStream):String {
            val out=StringBuilder()
            while(out.length<16384) {
                val byte=input.read()
                check(byte>=0){"连接提前结束"}
                if(byte==10)return out.toString().trimEnd('\r')
                out.append(byte.toChar())
            }
            error("请求头过长")
        }
        private fun respond(socket:Socket,status:Int,label:String,body:String,type:String="text/plain") {
            val bytes=body.toByteArray()
            socket.getOutputStream().apply {
                write("HTTP/1.1 $status $label\r\nContent-Type: $type\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
                write(bytes);flush()
            }
        }
    }
}
