package ai.sol.next.core.net

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class SolExternalInteropTest {
    private val json=Json
    private fun call(method:String,params:JsonObject=buildJsonObject {},id:JsonElement=JsonPrimitive(1),invoke:(String,JsonObject)->JsonObject={_,_->error("unexpected dispatch")}):SolExternalInterop.Reply =
        SolExternalInterop.handle(buildJsonObject {put("jsonrpc","2.0");put("id",id);put("method",method);put("params",params)}.toString(),SolExternalInterop.PROTOCOL,"test",invoke)
    private fun objectOf(reply:SolExternalInterop.Reply)=json.parseToJsonElement(reply.body).jsonObject
    @Test fun initializationNegotiatesSupportedVersionAndAdvertisesOnlyTools() {
        for(v in listOf("2025-11-25","2025-06-18","2025-03-26","unknown-future")) {
            val result=objectOf(call("initialize",buildJsonObject {put("protocolVersion",v);put("capabilities",buildJsonObject {});put("clientInfo",buildJsonObject {put("name","test");put("version","1")})}))["result"]!!.jsonObject
            assertEquals(if(v in SolExternalInterop.versions)v else SolExternalInterop.PROTOCOL,result["protocolVersion"]!!.jsonPrimitive.content)
            assertEquals(setOf("tools"),result["capabilities"]!!.jsonObject.keys)
            assertEquals("sol-next",result["serverInfo"]!!.jsonObject["name"]!!.jsonPrimitive.content)
        }
    }
    @Test fun toolsAreDiscoverableWithoutDispatchAndDescribeTheirEffects() {
        val result=objectOf(call("tools/list"))["result"]!!.jsonObject
        val tools=result["tools"]!!.jsonArray
        assertEquals(listOf("sol_run","sol_task","sol_status"),tools.map {it.jsonObject["name"]!!.jsonPrimitive.content})
        assertEquals(JsonPrimitive(false),tools.first().jsonObject["annotations"]!!.jsonObject["idempotentHint"])
        assertEquals(JsonPrimitive(true),tools.last().jsonObject["annotations"]!!.jsonObject["readOnlyHint"])
        assertTrue(tools.all {it.jsonObject["inputSchema"]!!.jsonObject["additionalProperties"]==JsonPrimitive(false)})
    }
    @Test fun aToolCallDispatchesOnceAndPreservesTheOriginalInstruction() {
        var calls=0
        val text="请打开地图查询火车站的位置"
        val reply=call("tools/call",buildJsonObject {put("name","sol_run");put("arguments",buildJsonObject {put("query",text)})},JsonPrimitive("request-a")){name,args->
            calls++;assertEquals("sol_run",name);assertEquals(text,args["query"]!!.jsonPrimitive.content)
            buildJsonObject {put("ok",true);put("task_id","ext_test");put("status","running")}
        }
        assertEquals(1,calls)
        val obj=objectOf(reply)
        assertEquals(JsonPrimitive("request-a"),obj["id"])
        val result=obj["result"]!!.jsonObject
        assertEquals(JsonPrimitive(false),result["isError"])
        assertEquals("running",result["structuredContent"]!!.jsonObject["status"]!!.jsonPrimitive.content)
        assertEquals(result["structuredContent"],json.parseToJsonElement(result["content"]!!.jsonArray.single().jsonObject["text"]!!.jsonPrimitive.content))
    }
    @Test fun invalidQueriesUnknownToolsAndUnexpectedArgumentsNeverDispatch() {
        val inputs=listOf(
            buildJsonObject {put("name","sol_run");put("arguments",buildJsonObject {put("query","")})},
            buildJsonObject {put("name","sol_run");put("arguments",buildJsonObject {put("query","x".repeat(4001))})},
            buildJsonObject {put("name","sol_run");put("arguments",buildJsonObject {put("query",42)})},
            buildJsonObject {put("name","sol_run");put("arguments",buildJsonObject {put("query","task");put("shell","id")})},
            buildJsonObject {put("name","shell");put("arguments",buildJsonObject {put("command","id")})},
            buildJsonObject {put("name","sol_status");put("arguments",buildJsonObject {put("all_history",true)})},
            buildJsonObject {put("name","sol_task");put("arguments",buildJsonObject {})})
        for(input in inputs)assertEquals(-32602,objectOf(call("tools/call",input))["error"]!!.jsonObject["code"]!!.jsonPrimitive.int)
    }
    @Test fun taskLookupAndStatusReuseTheBoundExecutor() {
        val seen=mutableListOf<String>()
        for(name in listOf("sol_task","sol_status")) {
            call("tools/call",buildJsonObject {put("name",name);put("arguments",buildJsonObject {if(name=="sol_task")put("task_id","ext_test")})}){n,a->
                seen+=n
                if(n=="sol_task")assertEquals(JsonPrimitive("ext_test"),a["task_id"]) else assertTrue(a.isEmpty())
                buildJsonObject {put("ok",true)}
            }
        }
        assertEquals(listOf("sol_task","sol_status"),seen)
    }
    @Test fun notificationsAreEmptyAndCannotSubmitPhoneWork() {
        val notification=SolExternalInterop.handle("""{"jsonrpc":"2.0","method":"notifications/initialized"}""","","test"){_,_->error("no dispatch")}
        assertEquals(202,notification.status);assertEquals("",notification.body)
        val missingId=SolExternalInterop.handle("""{"jsonrpc":"2.0","method":"tools/call","params":{"name":"sol_run","arguments":{"query":"task"}}}""","","test"){_,_->error("no dispatch")}
        assertEquals(400,missingId.status)
    }
    @Test fun malformedBatchesAndInvalidIdentifiersCannotExecute() {
        for(raw in listOf("{","[]","null","""{"jsonrpc":"1.0","id":1,"method":"ping"}""","""{"jsonrpc":"2.0","id":false,"method":"ping"}""","""{"jsonrpc":"2.0","id":null,"method":"ping"}""")) {
            val r=SolExternalInterop.handle(raw,"","test"){_,_->error("no dispatch")}
            assertEquals(raw,400,r.status)
            assertTrue(objectOf(r).containsKey("error"))
        }
        assertEquals(400,SolExternalInterop.handle("{}","unsupported","test"){_,_->error("no dispatch")}.status)
    }
    @Test fun errorsStayWithinJsonRpcAndDoNotLeakExceptionDetails() {
        assertEquals(-32601,objectOf(call("tools/not-a-method"))["error"]!!.jsonObject["code"]!!.jsonPrimitive.int)
        val r=call("tools/call",buildJsonObject {put("name","sol_status")}){_,_->throw IllegalStateException("private internal detail")}
        assertFalse(r.body.contains("private internal detail"))
        assertEquals(-32603,objectOf(r)["error"]!!.jsonObject["code"]!!.jsonPrimitive.int)
        val missing=call("tools/call",buildJsonObject {put("name","sol_task");put("arguments",buildJsonObject {put("task_id","missing")})}){_,_->buildJsonObject {put("ok",false);put("error","task_not_found")}}
        assertEquals(JsonPrimitive(true),objectOf(missing)["result"]!!.jsonObject["isError"])
    }
    @Test fun openApiAndCapabilitiesAgreeWithTheMinimalProtocolSurface() {
        val api=SolExternalInterop.openApi("test")
        assertEquals("3.1.1",api["openapi"]!!.jsonPrimitive.content)
        assertEquals(2,api["security"]!!.jsonArray.size)
        val paths=api["paths"]!!.jsonObject
        assertEquals(setOf("/v1/capabilities","/v1/run","/v1/tasks/{id}","/mcp"),paths.keys)
        assertTrue(paths["/v1/run"]!!.jsonObject["post"]!!.jsonObject["responses"]!!.jsonObject.containsKey("202"))
        assertEquals("/openapi.json",SolExternalInterop.capabilities("test")["openapi"]!!.jsonPrimitive.content)
        assertFalse(api.toString().contains("apiToken"))
        assertFalse(api.toString().contains("shell"))
    }
}
