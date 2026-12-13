package ai.sol.next.core.net

import kotlinx.serialization.json.*

/** Protocol adapter only. Authentication and execution remain in the existing Android bridge. */
object SolExternalInterop {
    const val PROTOCOL="2025-11-25"
    val versions=setOf(PROTOCOL,"2025-06-18","2025-03-26")
    data class Reply(val status:Int,val body:String)
    private val json=Json {ignoreUnknownKeys=false;isLenient=false}
    private fun schema(properties:JsonObject,required:List<String> = emptyList())=buildJsonObject {
        put("type","object");put("properties",properties);put("additionalProperties",false)
        if(required.isNotEmpty())put("required",JsonArray(required.map(::JsonPrimitive)))
    }
    private fun string(description:String,max:Int)=buildJsonObject {put("type","string");put("description",description);put("minLength",1);put("maxLength",max)}
    private val runSchema=schema(buildJsonObject {put("query",string("Instruction to run through Sol Next's existing assistant and permission checks.",4000))},listOf("query"))
    private val taskSchema=schema(buildJsonObject {put("task_id",string("ID returned by sol_run. Poll this ID instead of resubmitting the instruction.",128))},listOf("task_id"))
    private val statusSchema=schema(buildJsonObject {})
    fun tools():JsonArray=buildJsonArray {
        for((name,description,input) in listOf(
            Triple("sol_run","Submit one instruction to Sol Next. Returns a task ID immediately. This does not mean the phone task is finished.",runSchema),
            Triple("sol_task","Read one external task by its returned task ID, including its reply and error.",taskSchema),
            Triple("sol_status","Read whether the assistant is busy or under human control. Does not return conversation history.",statusSchema))) {
            add(buildJsonObject {
                put("name",name);put("description",description);put("inputSchema",input)
                put("annotations",buildJsonObject {
                    put("readOnlyHint",name!="sol_run");put("idempotentHint",name!="sol_run")
                    put("destructiveHint",name=="sol_run");put("openWorldHint",name=="sol_run")
                })
            })
        }
    }
    fun capabilities(version:String)=buildJsonObject {
        put("name","Sol Next");put("version",version)
        put("mcp",buildJsonObject {put("url","/mcp");put("transport","streamable-http");put("response","application/json");put("protocolVersions",JsonArray(versions.map(::JsonPrimitive)));put("serverSessions",false)})
        put("openapi","/openapi.json");put("taskSubmit","/v1/run");put("taskStatus","/v1/tasks/{id}")
        put("authentication","Bearer or X-Sol-Token required for every interoperability endpoint")
        put("tools",tools());put("executionPolicy","Existing Sol Next permissions, human handoff and confirmation rules apply")
    }
    fun openApi(version:String)=buildJsonObject {
        put("openapi","3.1.1")
        put("info",buildJsonObject {put("title","Sol Next local assistant API");put("version",version);put("description","Enable the External API in Sol Next. Default binding is loopback. MCP and metadata always require the user-issued token.")})
        put("servers",buildJsonArray {add(buildJsonObject {put("url","/");put("description","The same host and port serving this document")})})
        put("security",buildJsonArray {add(buildJsonObject {put("bearerAuth",JsonArray(emptyList()))});add(buildJsonObject {put("solToken",JsonArray(emptyList()))})})
        put("components",buildJsonObject {put("securitySchemes",buildJsonObject {
            put("bearerAuth",buildJsonObject {put("type","http");put("scheme","bearer")})
            put("solToken",buildJsonObject {put("type","apiKey");put("in","header");put("name","X-Sol-Token")})
        })})
        put("paths",buildJsonObject {
            fun endpoint(path:String,method:String,operation:String,description:String,body:JsonObject?=null,code:String="200",idParam:Boolean=false) {
                put(path,buildJsonObject {put(method,buildJsonObject {
                    put("operationId",operation);put("summary",description)
                    if(idParam)put("parameters",buildJsonArray {add(buildJsonObject {put("name","id");put("in","path");put("required",true);put("schema",string("External task ID",128))})})
                    if(body!=null)put("requestBody",buildJsonObject {put("required",true);put("content",buildJsonObject {put("application/json",buildJsonObject {put("schema",body)})})})
                    put("responses",buildJsonObject {
                        put(code,buildJsonObject {put("description",if(code=="202")"Task accepted. Poll the returned task ID." else "Successful response");put("content",buildJsonObject {put("application/json",buildJsonObject {put("schema",buildJsonObject {put("type","object")})})})})
                        if(path=="/v1/run")put("200",buildJsonObject {put("description","Synchronous response when sync=true. Inspect status and error; the task may still be running.")})
                        if(path=="/v1/tasks/{id}")put("404",buildJsonObject {put("description","Unknown task ID or record no longer retained")})
                        if(path=="/mcp")put("202",buildJsonObject {put("description","Notification accepted; empty response body")})
                        put("401",buildJsonObject {put("description","Missing or invalid token")})
                        put("403",buildJsonObject {put("description","Origin rejected")})
                        put("400",buildJsonObject {put("description","Invalid request")})
                    })
                })})
            }
            endpoint("/v1/capabilities","get","solCapabilities","Discover supported protocols and callable tools")
            endpoint("/v1/run","post","solSubmit","Submit a natural-language task through the existing assistant",schema(buildJsonObject {
                put("q",string("Complete task instruction",4000));put("sync",buildJsonObject {put("type","boolean");put("default",false)})
                put("timeout_sec",buildJsonObject {put("type","integer");put("minimum",5);put("maximum",300);put("default",90)})
            },listOf("q")),"202")
            endpoint("/v1/tasks/{id}","get","solReadTask","Read the status and result of an external task",idParam=true)
            endpoint("/mcp","post","solMcp","MCP JSON-RPC endpoint. Initialize, then discover and invoke tools.",buildJsonObject {put("type","object");put("description","MCP JSON-RPC 2.0 request. Accept application/json and text/event-stream. Notifications return HTTP 202 with an empty body.")})
        })
    }
    fun handle(raw:String,protocolHeader:String,appVersion:String,invoke:(String,JsonObject)->JsonObject):Reply {
        fun error(code:Int,message:String,id:JsonElement=JsonNull,status:Int=200)=Reply(status,buildJsonObject {
            put("jsonrpc","2.0");put("id",id);put("error",buildJsonObject {put("code",code);put("message",message)})
        }.toString())
        if(protocolHeader.isNotBlank() && protocolHeader !in versions)return error(-32600,"Unsupported MCP-Protocol-Version",status=400)
        val parsed=try {json.parseToJsonElement(raw)}catch(_:Exception){return error(-32700,"Parse error",status=400)}
        val request=parsed as? JsonObject ?: return error(-32600,"A single JSON-RPC object is required",status=400)
        val id=request["id"]
        if(request["jsonrpc"]!=JsonPrimitive("2.0"))return error(-32600,"Invalid JSON-RPC version",status=400)
        val method=(request["method"] as? JsonPrimitive)?.takeIf {it.isString}?.content
            ?: return error(-32600,"Missing method",status=400)
        if(id==null) {
            return if(method in setOf("notifications/initialized","notifications/cancelled","notifications/progress"))Reply(202,"")
                else error(-32600,"This method requires a request ID",status=400)
        }
        if(id !is JsonPrimitive || id is JsonNull || (!id.isString && id.doubleOrNull?.isFinite()!=true))
            return error(-32600,"Invalid request ID",status=400)
        val params=request["params"]?.let {it as? JsonObject ?: return error(-32602,"params must be an object",id)} ?: buildJsonObject {}
        fun success(result:JsonObject)=Reply(200,buildJsonObject {put("jsonrpc","2.0");put("id",id);put("result",result)}.toString())
        return when(method) {
            "initialize" -> {
                val requested=(params["protocolVersion"] as? JsonPrimitive)?.takeIf {it.isString}?.content.orEmpty()
                if(requested.isBlank() || params["capabilities"] !is JsonObject || params["clientInfo"] !is JsonObject)
                    error(-32602,"protocolVersion, capabilities and clientInfo are required",id)
                else success(buildJsonObject {
                    put("protocolVersion",requested.takeIf {it in versions} ?: PROTOCOL)
                    put("capabilities",buildJsonObject {put("tools",buildJsonObject {put("listChanged",false)})})
                    put("serverInfo",buildJsonObject {put("name","sol-next");put("title","Sol Next");put("version",appVersion)})
                    put("instructions","Use sol_run once, then poll sol_task. Task acceptance does not establish completion. Phone permissions and confirmation remain under the user's control.")
                })
            }
            "ping" -> success(buildJsonObject {})
            "tools/list" -> if(params["cursor"]?.let {it!=JsonNull && it!=JsonPrimitive("")}==true)
                error(-32602,"No continuation cursor is supported",id) else success(buildJsonObject {put("tools",tools())})
            "tools/call" -> {
                val name=(params["name"] as? JsonPrimitive)?.content.orEmpty()
                val arguments=params["arguments"]?.let {it as? JsonObject ?: return error(-32602,"arguments must be an object",id)} ?: buildJsonObject {}
                val allowed=when(name) {"sol_run"->setOf("query");"sol_task"->setOf("task_id");"sol_status"->emptySet();else->return error(-32602,"Unknown tool",id)}
                if(arguments.keys.any {it !in allowed})return error(-32602,"Unexpected tool arguments",id)
                val field=if(name=="sol_run")"query" else if(name=="sol_task")"task_id" else ""
                if(field.isNotEmpty()) {
                    val value=(arguments[field] as? JsonPrimitive)?.takeIf {it.isString}?.content
                    if(value==null || value.trim().isEmpty() || value.length>(if(name=="sol_run")4000 else 128))return error(-32602,"Invalid $field",id)
                }
                val result=try {invoke(name,arguments)}catch(_:Exception){return error(-32603,"Tool execution failed",id)}
                val failed=result["ok"]==JsonPrimitive(false) || result["status"]==JsonPrimitive("error")
                success(buildJsonObject {
                    put("content",buildJsonArray {add(buildJsonObject {put("type","text");put("text",result.toString())})})
                    put("structuredContent",result);put("isError",failed)
                })
            }
            else -> error(-32601,"Method not found",id)
        }
    }
}
