package ai.sol.next.core.plugins

import ai.sol.next.core.plugins.SolPluginPlazaSpec.SolPluginManifest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.Proxy
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Source previews have no installation, shell, model, telemetry or MCP invocation side effects. */
object SolPluginSources {
    const val MAX_BYTES = 512 * 1024
    const val MAX_ENTRIES = 100
    enum class Format { SOL_MANIFEST, SKILL_MD, MCP_HTTP, MCP_STDIO, OPENAPI }
    data class Operation(val method:String,val path:String,val summary:String,val operationId:String="",val importable:Boolean=false)
    data class Entry(
        val name:String,
        val format:Format,
        val source:String,
        val sha256:String,
        val summary:String,
        val manifest:SolPluginManifest?=null,
        val requirements:List<String> = emptyList(),
        val installable:Boolean=false,
        val previewText:String="",
        val operations:List<Operation> = emptyList(),
    )
    data class SourceRef(val name:String,val url:String,val sha256:String="")
    data class Preview(val entries:List<Entry> = emptyList(),val warnings:List<String> = emptyList(),val error:String?=null,val sources:List<SourceRef> = emptyList())
    data class Download(val status:Int,val bytes:ByteArray,val contentType:String="")
    fun interface Fetcher { suspend fun get(url:String):Download }

    private val json=Json {ignoreUnknownKeys=true}
    private val files=listOf("sol-plugin.json","registry.json","SKILL.md","server.json","openapi.json")
    private val namePattern=Regex("[A-Za-z0-9_.-]+")
    private val secret=Regex("""(?i)(?:\bBearer\s+[A-Za-z0-9._~+/-]{8,}|\bsk-[A-Za-z0-9_-]{12,}|(?:api[_-]?key|access[_-]?token|password|client[_-]?secret)\s*[:=]\s*["']?[^\s"',;}]{6,})""")
    private val sensitiveQuery=Regex("""(?i)(?:token|key|secret|password|signature|authorization|credential|sig)""")
    private val http by lazy {
        OkHttpClient.Builder().proxy(Proxy.NO_PROXY).followRedirects(false).followSslRedirects(false)
            .cookieJar(CookieJar.NO_COOKIES).connectTimeout(4,TimeUnit.SECONDS)
            .readTimeout(7,TimeUnit.SECONDS).callTimeout(10,TimeUnit.SECONDS).build()
    }
    private fun sha(bytes:ByteArray)=MessageDigest.getInstance("SHA-256").digest(bytes).joinToString(""){"%02x".format(it)}
    private fun clean(value:String)=secret.replace(value,"[已隐藏凭据]")
    private fun JsonObject.text(key:String)=(this[key] as? JsonPrimitive)?.contentOrNull.orEmpty()
    private fun id(source:String,key:String)="import.sol."+sha((source+"\n"+key).toByteArray()).take(24)
    private fun sourceLabel(value:String):String {
        val url=value.toHttpUrlOrNull()
        return if(url!=null)url.newBuilder().username("").password("").query(null).fragment(null).build().toString()
        else clean(value).take(240)
    }
    private fun safeUrl(value:String):HttpUrl?=value.trim().toHttpUrlOrNull()?.takeIf {
        it.isHttps && it.username.isEmpty() && it.password.isEmpty() && it.fragment==null
    }
    private fun endpointAllowed(value:String):Boolean {
        val u=safeUrl(value) ?: return false
        if(u.queryParameterNames.any {sensitiveQuery.containsMatchIn(it)})return false
        return SolPluginPlazaSpec.validateManifest(SolPluginManifest("import.test.endpoint","远程工具","等待连接后核验工具",mcpEndpointUrl=value))==null
    }

    /** Lists bounded candidate files only inside the user-selected repository/directory. */
    fun candidates(input:String):List<String> {
        val clean=input.trim()
        val raw=if(clean.matches(Regex("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+")))"https://github.com/$clean" else clean
        val url=safeUrl(raw) ?: return emptyList()
        if(url.host=="github.com" && url.query==null) {
            val path=url.pathSegments.filter {it.isNotBlank()}
            if(path.size<2 || !namePattern.matches(path[0]) || !namePattern.matches(path[1]))return emptyList()
            val owner=path[0];val repo=path[1].removeSuffix(".git")
            fun rawFile(ref:String,tail:List<String>)=HttpUrl.Builder().scheme("https").host("raw.githubusercontent.com")
                .addPathSegment(owner).addPathSegment(repo).addPathSegment(ref).apply {tail.forEach(::addPathSegment)}.build().toString()
            if(path.size>=5 && path[2]=="blob")return listOf(rawFile(path[3],path.drop(4)))
            if(path.size>=4 && path[2]=="tree")return files.map {rawFile(path[3],path.drop(4)+it)}
            if(path.size==2)return listOf("main","master").flatMap {ref->files.map {rawFile(ref,listOf(it))}}
            return emptyList()
        }
        if(url.encodedPath.endsWith("/") && url.query==null)return files.map {url.newBuilder().addPathSegment(it).build().toString()}
        return listOf(url.toString())
    }

    suspend fun preview(input:String,fetcher:Fetcher=Fetcher(::download),expectedSha256:String?=null):Preview {
        if(expectedSha256!=null && !expectedSha256.matches(Regex("[0-9a-fA-F]{64}")))return Preview(error="SHA-256 应为 64 位十六进制字符。")
        val value=input.trim()
        if(value.startsWith("{") || value.startsWith("[") || value.startsWith("---")) {
            if(expectedSha256!=null && !sha(input.toByteArray()).equals(expectedSha256,true))return Preview(error="SHA-256 与预期不符。")
            return importText(input)
        }
        val targets=candidates(value)
        if(targets.isEmpty())return Preview(error="请提供 HTTPS 清单、GitHub 仓库地址，或直接粘贴 JSON / SKILL.md。")
        var unsupported:Preview?=null
        for(target in targets) {
            val response=try {fetcher.get(target)} catch(cancel:CancellationException){throw cancel}
                catch(_:Exception){continue}
            if(response.status in 300..399)return Preview(error="来源发生跳转，请核对并直接提供最终清单地址。")
            if(response.status !in 200..299)continue
            if(response.bytes.size>MAX_BYTES)return Preview(error="清单超过 512 KiB，请拆分目录或提供单项清单。")
            val body=try {Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(response.bytes)).toString()}
                catch(_:Exception){return Preview(error="来源不是有效的 UTF-8 文本。")}
            if(expectedSha256!=null && !sha(response.bytes).equals(expectedSha256,true))return Preview(error="SHA-256 与预期不符，未导入。")
            val parsed=importText(body,target)
            if(parsed.entries.isNotEmpty() || parsed.sources.isNotEmpty())return parsed
            unsupported=parsed
        }
        return unsupported ?: Preview(error="未取得可读取的插件清单。可直接提供文件地址或粘贴文件内容。")
    }

    private suspend fun download(url:String):Download=suspendCancellableCoroutine { continuation->
        val call=http.newCall(Request.Builder().url(url).header("Accept","application/json, text/markdown, text/plain").get().build())
        continuation.invokeOnCancellation {call.cancel()}
        call.enqueue(object:Callback {
            override fun onFailure(call:Call,e:IOException) {if(continuation.isActive)continuation.resumeWithException(e)}
            override fun onResponse(call:Call,response:Response) {
                try {
                    val result=response.use {r->
                        val content=r.body
                        if((content?.contentLength() ?: 0)>MAX_BYTES)throw IOException("Manifest too large")
                        val bytes=ByteArrayOutputStream()
                        content?.byteStream()?.use {stream->
                            val buffer=ByteArray(8192)
                            while(true) {
                                val n=stream.read(buffer)
                                if(n<0)break
                                if(bytes.size()+n>MAX_BYTES)throw IOException("Manifest too large")
                                bytes.write(buffer,0,n)
                            }
                        }
                        Download(r.code,bytes.toByteArray(),r.header("Content-Type").orEmpty())
                    }
                    if(continuation.isActive)continuation.resume(result)
                }catch(e:Exception){if(continuation.isActive)continuation.resumeWithException(e)}
            }
        })
    }

    /** Parses user-supplied text in memory. It never follows URLs or loads local files. */
    fun importText(text:String,sourceLabel:String="本地导入"):Preview {
        if(text.length>MAX_BYTES || text.toByteArray().size>MAX_BYTES)return Preview(error="清单超过 512 KiB。")
        if('\u0000' in text)return Preview(error="清单包含无效字符。")
        val source=SolPluginSources.sourceLabel(sourceLabel);val hash=sha(text.toByteArray())
        val raw=text.trim().removePrefix("\uFEFF").trim()
        if(raw.startsWith("---"))return skill(raw,source,hash)
        if(!raw.startsWith("{") && !raw.startsWith("["))return Preview(error="未识别为 Sol 清单、SKILL.md、MCP 元数据或 OpenAPI JSON。")
        if(!boundedJson(raw))return Preview(error="JSON 嵌套过深或结构不完整。")
        val root=try {json.parseToJsonElement(raw)}catch(_:Exception){return Preview(error="JSON 格式无效，请提供完整清单。")}
        val entries=ArrayList<Entry>();val warnings=ArrayList<String>();val references=ArrayList<SourceRef>()
        fun visit(node:JsonElement,depth:Int=0) {
            if(entries.size>=MAX_ENTRIES || depth>8)return
            if(node is JsonArray) {node.take(MAX_ENTRIES).forEach{visit(it,depth+1)};return}
            val o=node as? JsonObject ?: return
            when {
                o.containsKey("openapi") || o.containsKey("swagger") -> entries+=openApi(o,source,hash)
                o["mcpServers"] is JsonObject || o["servers"] is JsonObject -> {
                    val servers=(o["mcpServers"] ?: o["servers"]) as JsonObject
                    servers.entries.take(MAX_ENTRIES).forEach{(name,value)->(value as? JsonObject)?.let{entries+=mcp(name,it,source,hash)}}
                }
                o["remotes"] is JsonArray || o["packages"] is JsonArray -> {
                    val remotes=o["remotes"] as? JsonArray
                    if(!remotes.isNullOrEmpty())remotes.take(MAX_ENTRIES).forEach {r->
                        (r as? JsonObject)?.let {entries+=mcp(o.text("name").ifBlank{"MCP Server"},it,source,hash,o.text("description"))}
                    } else entries+=Entry(clean(o.text("name").ifBlank{"本地 MCP 服务"}),Format.MCP_STDIO,source,hash,
                        "服务包元数据预览",requirements=listOf("需要对应 Node、Python 或容器运行环境；本次不下载或启动程序"))
                }
                o["server"] is JsonObject -> visit(o.getValue("server"),depth+1)
                o["plugins"] is JsonArray -> visit(o.getValue("plugins"),depth+1)
                o["items"] is JsonArray -> visit(o.getValue("items"),depth+1)
                o["servers"] is JsonArray -> visit(o.getValue("servers"),depth+1)
                o.containsKey("id") && o.containsKey("name") -> entries+=native(o,source,hash)
                o.containsKey("command") || o.containsKey("url") && (o.containsKey("transport") || o.containsKey("type")) ->
                    entries+=mcp(o.text("name").ifBlank{"MCP Server"},o,source,hash)
                o.containsKey("url") || o.containsKey("manifestUrl") || o.containsKey("skillUrl") -> {
                    val value=o.text("manifestUrl").ifBlank{o.text("skillUrl")}.ifBlank{o.text("url")}
                    val url=safeUrl(value)
                    if(url!=null && url.queryParameterNames.none{sensitiveQuery.containsMatchIn(it)}) {
                        val expected=o.text("sha256").takeIf{it.matches(Regex("[0-9a-fA-F]{64}"))}.orEmpty()
                        references+=SourceRef(clean(o.text("name").ifBlank{"来源文件"}),url.toString(),expected)
                    }
                    warnings+="目录包含文件地址，请选择具体地址单独预览。未自动下载外链。"
                }
                else -> warnings+="有条目未识别为支持的声明格式。"
            }
        }
        visit(root)
        if(entries.size>=MAX_ENTRIES)warnings+="本次最多预览 100 项，请按来源拆分较大的目录。"
        val unique=entries.distinctBy {listOf(it.format.name,it.manifest?.id.orEmpty(),it.name,it.previewText)}.take(MAX_ENTRIES)
        return Preview(unique,warnings.distinct(),if(unique.isEmpty() && references.isEmpty() && warnings.isEmpty())"没有可预览的插件条目。" else null,references.distinctBy{it.url}.take(MAX_ENTRIES))
    }

    private fun native(o:JsonObject,source:String,hash:String):Entry {
        val requires=ArrayList<String>()
        val original=try {json.decodeFromString<SolPluginManifest>(o.toString())}catch(_:Exception){null}
        if(original==null)return Entry(clean(o.text("name").ifBlank{"Sol 插件"}),Format.SOL_MANIFEST,source,hash,
            "清单字段不完整",requirements=listOf("需要 id、name、tagline 及可用规则或端点"))
        val danger=secret.containsMatchIn(original.systemPromptRule+" "+original.description+" "+original.quickActions.joinToString{it.prompt})
        val endpoint=original.mcpEndpointUrl
        if(endpoint.isNotEmpty() && !endpointAllowed(endpoint))requires+="端点需要单独配置；仅导入不含凭据的公网 HTTPS MCP 端点"
        if(danger)requires+="清单含疑似凭据，请移除后重新导入"
        val manifest=original.copy(id=id(source,original.id),name=clean(original.name),tagline=clean(original.tagline),
            description=clean(original.description),repoUrl=original.repoUrl.takeIf{endpointAllowed(it) && it.toHttpUrlOrNull()?.query==null}.orEmpty(),
            verified=false,downloads=0,stars=0,createdAtMs=0)
        SolPluginPlazaSpec.validateManifest(manifest)?.let(requires::add)
        return Entry(clean(original.name),Format.SOL_MANIFEST,source,hash,clean(original.tagline),
            manifest=manifest.takeIf{requires.isEmpty()},requirements=requires.distinct(),installable=requires.isEmpty(),
            previewText=clean(original.systemPromptRule).take(16000))
    }

    private fun skill(raw:String,source:String,hash:String):Preview {
        val lines=raw.lines()
        if(lines.first().trim()!="---")return Preview(error="SKILL.md 需要完整的 YAML 头部。")
        val end=lines.drop(1).indexOfFirst{it.trim()=="---"}.let{if(it<0)-1 else it+1}
        if(end<0)return Preview(error="SKILL.md 头部未结束。")
        val front=lines.subList(1,end)
        fun scalar(key:String):String {
            val index=front.indexOfFirst{it.startsWith("$key:")}
            if(index<0)return ""
            var value=front[index].substringAfter(':').trim()
            if(value in setOf("|",">","|-",">-"))value=front.drop(index+1).takeWhile{it.isBlank() || it.firstOrNull()?.isWhitespace()==true}.joinToString(" "){it.trim()}
            return value.removeSurrounding("\"").removeSurrounding("'").trim()
        }
        val name=scalar("name");val description=scalar("description");val body=lines.drop(end+1).joinToString("\n").trim()
        if(name.isBlank() || description.isBlank() || body.isBlank())return Preview(error="SKILL.md 需要 name、description 和说明正文。")
        val requirements=ArrayList<String>()
        val metadata=front.joinToString("\n")
        if(Regex("""(?i)(?:requires|install|primaryEnv|bins|anyBins|allowed-tools|os)\s*:|["'](?:requires|install|primaryEnv|bins|anyBins|os)["']\s*:""").containsMatchIn(metadata))
            requirements+="技能声明了运行环境或工具依赖，需要在对应运行环境中准备"
        if(Regex("""(?i)(?:scripts|references|assets)/|\{baseDir\}|```(?:bash|sh|python|powershell|javascript|typescript)""").containsMatchIn(body))
            requirements+="包含伴随文件或程序步骤；当前只读取 SKILL.md，没有下载或执行附属程序"
        if(secret.containsMatchIn(raw))requirements+="技能含疑似凭据，请移除后重新导入"
        if(body.length>16000)requirements+="正文超过当前插件规则长度，需通过完整技能包运行环境读取"
        val manifest=SolPluginManifest(id(source,name),clean(name).take(36).let{if(it.length<2)it+"技能" else it},clean(description).take(180).let{if(it.trim().length<6)it+" · 技能说明" else it},
            description=clean(description),kind="skill_pack",authorName="Imported skill",authorHandle="",repoUrl=source.takeIf{endpointAllowed(it)}.orEmpty(),
            systemPromptRule=body,permissions=emptyList())
        SolPluginPlazaSpec.validateManifest(manifest)?.let(requirements::add)
        return Preview(listOf(Entry(clean(name),Format.SKILL_MD,source,hash,"技能说明，可在对话中使用",manifest.takeIf{requirements.isEmpty()},
            requirements.distinct(),requirements.isEmpty(),clean(body).take(16000))))
    }

    private fun mcp(name:String,o:JsonObject,source:String,hash:String,description:String=""):Entry {
        val command=o.text("command")
        val type=o.text("type").ifBlank{o.text("transport")}.lowercase()
        val endpoint=o.text("url").ifBlank{o.text("endpointUrl")}
        val requirements=ArrayList<String>()
        if(command.isNotEmpty() || type=="stdio")return Entry(clean(name),Format.MCP_STDIO,source,hash,
            "本地进程 MCP 配置预览",requirements=listOf("需要配对电脑或兼容的程序运行环境","未执行 command、args、env 或安装脚本"),previewText="stdio · "+clean(command.substringAfterLast('/')).take(80))
        if(type !in setOf("","http","streamable-http","streamable_http"))requirements+="当前仅支持 Streamable HTTP 配置；此传输类型需额外适配"
        if(!endpointAllowed(endpoint))requirements+="请在连接设置中配置不含凭据的公网 HTTPS 端点"
        if(o["headers"]!=null || o["env"]!=null || o["environmentVariables"]!=null)requirements+="认证头和环境变量不会导入，请在服务连接设置中单独配置"
        if((o["disabled"] as? JsonPrimitive)?.booleanOrNull==true || (o["enabled"] as? JsonPrimitive)?.booleanOrNull==false)requirements+="原配置处于禁用状态"
        val display=clean(name).take(36).ifBlank{"MCP Server"}.padEnd(2,' ')
        val manifest=SolPluginManifest(id(source,name+"|"+sourceLabel(endpoint)),display,"远程 MCP 工具连接",clean(description),
            authorName="Imported MCP",authorHandle="",category="mcp",kind="mcp",mcpEndpointUrl=endpoint,permissions=listOf("network","mcp_call"))
        return Entry(clean(name),Format.MCP_HTTP,source,hash,"可导入连接配置，实际工具需连接后发现",manifest.takeIf{requirements.isEmpty()},
            requirements,requirements.isEmpty(),"Streamable HTTP · "+sourceLabel(endpoint))
    }

    private fun openApi(o:JsonObject,source:String,hash:String):Entry {
        val info=o["info"] as? JsonObject
        val version=o.text("openapi").ifBlank{o.text("swagger")}
        val operations=ArrayList<Operation>()
        val tools=ArrayList<SolHttpTool>()
        val paths=o["paths"] as? JsonObject
        paths?.entries?.take(200)?.forEach{(path,definition)->
            val pathItem=definition as? JsonObject ?: return@forEach
            for((method,value) in pathItem) {
                if(method.lowercase() !in setOf("get","post","put","patch","delete","head","options","trace"))continue
                val op=value as? JsonObject ?: continue
                if(operations.size>=200)break
                val summary=clean(op.text("summary").ifBlank{op.text("description")}).take(500)
                val tool=if(version.startsWith("3.") && tools.size<32)httpTool(o,pathItem,op,path,method,tools.size) else null
                if(tool!=null)tools+=tool
                operations+=Operation(method.uppercase(),clean(path),summary,clean(op.text("operationId")),tool!=null)
            }
        }
        val requirements=mutableListOf<String>()
        if(tools.size<operations.size)requirements+="${operations.size-tools.size} 个操作仅供预览，需要更完整的 HTTP 适配或授权"
        if(tools.isEmpty())requirements+="没有可直接导入的单字符串 GET / POST 工具"
        if(o.toString().contains("\"\$ref\""))requirements+="引用文件没有自动读取"
        val name=clean(info?.text("title").orEmpty().ifBlank{"OpenAPI 接口"})
        val manifest=SolPluginManifest(id(source,name),name.take(36).let{if(it.length<2)it+"接口" else it},
            "OpenAPI 简洁接口工具",description=clean(info?.text("description").orEmpty()).take(16000),
            version=info?.text("version").orEmpty().ifBlank{"1.0.0"},kind="action_bundle",authorName="Imported API",authorHandle="",
            permissions=listOf("network"),httpTools=tools)
        val validation=if(tools.isEmpty())null else SolPluginPlazaSpec.validateManifest(manifest)
        if(validation!=null)requirements+=validation
        return Entry(name,Format.OPENAPI,source,hash,
            "OpenAPI $version · ${operations.size} 个操作 · ${tools.size} 个可导入工具",manifest.takeIf{tools.isNotEmpty() && validation==null},
            requirements=requirements,installable=tools.isNotEmpty() && validation==null,
            previewText=clean(info?.text("description").orEmpty()).take(16000),operations=operations)
    }

    private fun httpTool(root:JsonObject,pathItem:JsonObject,op:JsonObject,path:String,method:String,index:Int):SolHttpTool? {
        if(method !in setOf("get","post") || !path.startsWith('/') || path.startsWith("//") ||
            path.any{it in "{}?#\\"} || path.split('/').any{it in setOf(".","..") || it.contains("%2e",true)} || path.contains("%7b",true) || path.contains("%7d",true) || pathItem.containsKey("$"+"ref"))return null
        val security=if(op.containsKey("security"))op["security"] else root["security"]
        if(security!=null && (security !is JsonArray || security.isNotEmpty()))return null
        val servers=(op["servers"] ?: pathItem["servers"] ?: root["servers"]) as? JsonArray ?: return null
        val server=servers.singleOrNull() as? JsonObject ?: return null
        val base=safeUrl(server.text("url")) ?: return null
        if(base.query!=null || server.text("url").any{it in "{}"})return null
        val endpoint=base.newBuilder().encodedPath(base.encodedPath.trimEnd('/')+path).build().toString()
        val inherited=pathItem["parameters"] as? JsonArray ?: JsonArray(emptyList())
        val own=op["parameters"] as? JsonArray ?: JsonArray(emptyList())
        if((pathItem.containsKey("parameters") && pathItem["parameters"] !is JsonArray) ||
            (op.containsKey("parameters") && op["parameters"] !is JsonArray))return null
        val params=LinkedHashMap<Pair<String,String>,JsonObject>()
        for(v in inherited+own) {
            val param=v as? JsonObject ?: return null
            if(param.containsKey("$"+"ref"))return null
            params[param.text("in") to param.text("name")]=param
        }
        val argument=if(method=="get") {
            if(op.containsKey("requestBody"))return null
            val param=params.values.singleOrNull() ?: return null
            if(param.text("in")!="query" || param.text("style") !in setOf("","form") ||
                (param["allowReserved"] as? JsonPrimitive)?.booleanOrNull==true)return null
            val schema=param["schema"] as? JsonObject ?: return null
            if(schema.text("type")!="string" || schema.keys.any{it in setOf("$"+"ref","allOf","anyOf","oneOf","not","if")})return null
            param.text("name")
        } else {
            if(params.isNotEmpty())return null
            val body=op["requestBody"] as? JsonObject ?: return null
            if(body.containsKey("$"+"ref"))return null
            val content=body["content"] as? JsonObject ?: return null
            val media=content["application/json"] as? JsonObject ?: return null
            val schema=media["schema"] as? JsonObject ?: return null
            if(schema.text("type")!="object" || schema.keys.any{it in setOf("$"+"ref","allOf","anyOf","oneOf","not","if")})return null
            val properties=schema["properties"] as? JsonObject ?: return null
            val property=properties.entries.singleOrNull() ?: return null
            val shape=property.value as? JsonObject ?: return null
            if(shape.text("type")!="string" || shape.keys.any{it in setOf("$"+"ref","allOf","anyOf","oneOf","not","if")})return null
            val required=schema["required"]
            if(required!=null && (required !is JsonArray || required.any{(it as? JsonPrimitive)?.contentOrNull!=property.key}))return null
            property.key
        }
        val name="api_"+index+"_"+method
        val tool=SolHttpTool(name,endpoint,method.uppercase(),argument,description=clean(op.text("summary")).take(240))
        return tool.takeIf{it.validate()==null}
    }

    private fun boundedJson(value:String):Boolean {
        var depth=0;var quoted=false;var escape=false
        for(c in value) {
            if(quoted) {if(escape)escape=false else if(c=='\\')escape=true else if(c=='"')quoted=false;continue}
            when(c) {'"'->quoted=true;'[','{'->{depth++;if(depth>48)return false};']','}'->{depth--;if(depth<0)return false}}
        }
        return depth==0 && !quoted
    }
}
