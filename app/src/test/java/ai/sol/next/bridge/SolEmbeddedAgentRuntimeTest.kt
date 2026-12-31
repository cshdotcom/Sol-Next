package ai.sol.next.bridge

import ai.sol.next.core.net.SolMeshClient
import ai.sol.next.core.frontier.SolWebLookupBudget
import ai.sol.next.core.hyper.SolBuilderModelSelector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SolEmbeddedAgentRuntimeTest {
    private fun turnMeta(level: String, id: Int = 1) = """
        {"threadId":"t$id","sessionId":"s$id","callId":"call$id","x-codex-turn-metadata":{
            "thread_id":"t$id","session_id":"s$id","turn_id":"turn$id","model":"deepseek-flash",
            "reasoning_effort":"$level"}}
    """.trimIndent()

    private fun screenCall(
        meta: String, model: String? = "deepseek-flash", name: String = "sol_vscreen_exec", op: String = "",
    ): String? {
        // The model tries to supply its own effort and a second, otherwise valid envelope.
        val request = """{"jsonrpc":"2.0","id":5,"method":"tools/call",
           "params":{"name":"$name","_meta":$meta,"arguments":{"op":"$op","request_id":"same",
           "goal":"read","reasoning_effort":"xhigh","_meta":${turnMeta("xhigh")}}}}"""
        var called = false
        var selected: String? = null
        SolEmbeddedAgentRuntime.handleMcpJsonRpc(request, webModel = model) { tool, args, effort ->
            assertEquals(name, tool)
            assertEquals("same", args.getValue("request_id").jsonPrimitive.content)
            called = true
            selected = effort
            true to "ok"
        }
        assertTrue(called)
        return selected
    }

    @Test fun managedAndCustomEndpointsUseCredentialFreeHeadWarmRequests() {
        fun route(snapshot: SolMeshClient.PrimaryRouteSnapshot, profileId: String) =
            SolBuilderModelSelector.SelectedBuilderRoute(
                candidate = SolBuilderModelSelector.CandidateModel(
                    profileId = profileId,
                    displayName = snapshot.model,
                    baseUrl = snapshot.baseUrl,
                    modelId = snapshot.model,
                    apiKey = snapshot.apiKey,
                    protocol = snapshot.protocol,
                ),
                routeSnapshot = snapshot,
                effort = "low",
                autoStrongestFallback = false,
                capabilityScore = 0,
            )

        val managed = route(ManagedChatRoute.snapshot(), "managed:test")
        val custom = route(
            SolMeshClient.PrimaryRouteSnapshot(
                baseUrl = "https://relay.example/v1",
                apiKey = "should-not-be-copied",
                model = "custom-chat",
            ),
            "custom:test",
        )
        val bases = SolEmbeddedAgentRuntime.credentialFreeWarmBases(managed, listOf(custom))
        assertEquals(listOf(managed.routeSnapshot.baseUrl, custom.routeSnapshot.baseUrl), bases)

        val request = SolEmbeddedAgentRuntime.credentialFreeWarmRequest("https://relay.example/v1/models")
        assertEquals("HEAD", request.method)
        assertNull(request.body)
        for (header in listOf("Authorization", "x-api-key", "x-goog-api-key")) {
            assertNull("Warm-up must not send $header", request.header(header))
        }
    }

    @Test fun onlyTheCurrentWebTurnCanSelectScreenReasoning() {
        val meta = turnMeta("medium")
        assertEquals("medium", screenCall(meta))
        assertEquals("max", screenCall(turnMeta("xhigh"), name = "sol_task_bridge", op = "dispatch_parallel"))
        for (level in listOf("xhigh", "max", "ultra", "persistent")) {
            val native = turnMeta(level).replace("deepseek-flash", "gpt-6.2-astra")
            assertEquals("max", screenCall(native, model = "gpt-6.2-astra"))
        }
        for (op in listOf("wait_any", "wait_all", "steer", "resume_handback", "inspect"))
            assertNull(screenCall(meta, name = "sol_task_bridge", op = op))
        assertNull(screenCall(meta, name = "sol_os_action"))
        assertNull(screenCall(meta, model = null))
        assertNull(screenCall(meta, model = "other"))
        for (invalid in listOf(
            "null", "{}", JsonPrimitive(meta).toString(), turnMeta("unsupported"),
            meta.replace("reasoning_effort", "other"), meta.replace("\"medium\"", "null"),
            meta.replace("\"medium\"", "true"), meta.replace("\"turn1\"", "\"\""),
            meta.replace("\"thread_id\":\"t1\"", "\"thread_id\":\"other\""),
            meta.replace("\"sessionId\":\"s1\"", "\"sessionId\":\"other\""),
            meta.replace("\"call1\"", "null"), meta.replace("x-codex-turn-metadata", "arguments"),
            """{"x-codex-turn-metadata":${JsonPrimitive(meta)}}""",
        )) assertNull(invalid, screenCall(invalid))
    }

    @Test fun simultaneousMcpThreadsKeepIndependentEffortsWithoutAStickyDefault() = runBlocking {
        val levels = listOf("none", "minimal", "low", "medium", "high", "xhigh")
        (1..48).map { id ->
            async(Dispatchers.Default) {
                val level = levels[id % levels.size]
                val selected = if (id % 3 == 0)
                    screenCall(turnMeta(level, id), name = "sol_task_bridge", op = "dispatch_parallel")
                else screenCall(turnMeta(level, id))
                assertEquals(if (level == "xhigh") "max" else level, selected)
                assertNull(screenCall("{}"))
            }
        }.awaitAll()
        Unit
    }

    @Test fun responsesAndMcpMetadataSelectTheSamePerTurnLookupBudget() {
        val request = Json.parseToJsonElement("""
            {"client_metadata":{"x-codex-turn-metadata":{
              "thread_id":"thread-a","session_id":"session-a","turn_id":"turn-a"}}}
        """).jsonObject
        assertEquals("turn-a", SolEmbeddedAgentRuntime.codexTurnIdFromResponsesMetadata(null, request))
        assertEquals("turn-b", SolEmbeddedAgentRuntime.codexTurnIdFromResponsesMetadata(
            """{"thread_id":"thread-b","turn_id":"turn-b"}""", request,
        ))
        assertEquals("turn-c", SolEmbeddedAgentRuntime.codexTurnIdFromResponsesMetadata(
            """{"x-codex-turn-metadata":"{\"thread_id\":\"thread-c\",\"turn_id\":\"turn-c\"}"}""", request,
        ))
        assertNull(SolEmbeddedAgentRuntime.codexTurnIdFromResponsesMetadata(
            """{"turn_id":null}""", Json.parseToJsonElement("{}").jsonObject,
        ))

        val registry = SolEmbeddedAgentRuntime.WebLookupBudgetRegistry()
        val a = registry.begin("item-a", "查酒店", "turn-a")
        val b = registry.begin("item-b", "查机票", "turn-b")
        assertTrue(a === registry.forCodexTurn("turn-a"))
        assertTrue(b === registry.forCodexTurn("turn-b"))
        assertFalse(a === b)
        assertEquals(SolWebLookupBudget.Claim.ALLOWED, a.claimSearch("杭州酒店入住日期"))
        assertEquals(SolWebLookupBudget.Claim.DUPLICATE, a.claimSearch("杭州酒店入住日期"))
        assertEquals(SolWebLookupBudget.Claim.ALLOWED, b.claimSearch("杭州酒店入住日期"))
        assertTrue(registry.begin("item-a", "查酒店", "turn-a") === a)
        val later = registry.begin("item-a", "查酒店", "turn-c")
        assertFalse(a === later)
        assertEquals(SolWebLookupBudget.Claim.ALLOWED, later.claimSearch("杭州酒店入住日期"))
        assertTrue(registry.forCodexTurn("turn-a") === a)
    }

    @Test fun mcpExecutorReceivesOnlyTrustedCodexTurnId() {
        fun call(meta: String): String? {
            var received: String? = null
            val req = """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{
                "name":"sol_web_search","arguments":{"query":"hotel"},"_meta":$meta}}"""
            SolEmbeddedAgentRuntime.scopedMcpJsonRpc(
                req, Json, null,
                toolExecutorWithTurnId = { _, _, _, _, turnId -> received = turnId; true to "ok" },
                toolExecutor = { _, _, _, _ -> error("turn-aware executor should run") },
            )
            return received
        }
        assertEquals("turn1", call(turnMeta("low")))
        assertNull(call(turnMeta("low").replace("\"thread_id\":\"t1\"", "\"thread_id\":\"other\"")))
        assertNull(call(turnMeta("low").replace("\"turn_id\":\"turn1\"", "\"turn_id\":null")))
    }

    @Test fun implicitScreenIdIsAtomicAndBoundToOwnerThreadTurnAndScreen() = runBlocking {
        val ids = SolEmbeddedAgentRuntime.AsyncScreenIds()
        fun key(account: String = "a@1", thread: String = "child", turn: String = "r1",
                target: String = "2", goal: String = "读取列表") =
            ids.resolve(account, thread, turn, Json.parseToJsonElement(
                """{"goal":"$goal","screen":"$target","await_result":false}""").jsonObject)
        val calls = List(32) { async(Dispatchers.Default) { key() } }.awaitAll()
        val first = requireNotNull(calls.first())
        assertTrue(first.matches(Regex("[a-zA-Z0-9_-]{1,80}")))
        assertEquals(setOf(first), calls.toSet())
        assertEquals(first, key(target = "v2", goal = " 读取列表 "))
        assertEquals(6, setOf(first, key(account = "a@2"), key(thread = "other"), key(turn = "r2"),
            key(target = "3"), key(goal = "读取标题")).filterNotNull().size)
        assertNull(key(thread = ""))
        assertNull(key(turn = ""))
    }

    @Test fun sameAsyncDispatchKeepsReceiptWhenLaterCallsSwitchToWaiting() {
        val ids = SolEmbeddedAgentRuntime.AsyncScreenIds()
        val fast = mutableListOf<String>()
        val dispatched = mutableListOf<String>()
        fun call(arguments: String, meta: String = turnMeta("low")) {
            val raw = """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{
                "name":"sol_vscreen_exec","arguments":$arguments,"_meta":$meta}}"""
            SolEmbeddedAgentRuntime.scopedMcpJsonRpc(raw, Json, null,
                asyncScreenId = { args, thread, turn -> ids.resolve("a@1", thread, turn, args) },
                vscreenExecFast = { args ->
                    fast += args["request_id"]?.jsonPrimitive?.content ?: "none"
                    ai.sol.next.bg.SkydiveVirtualCore.ToolResult(true, "fast")
                },
                toolExecutorWithTurnId = { _, args, _, _, _ ->
                    dispatched += args.getValue("request_id").jsonPrimitive.content
                    true to "completed"
                },
                toolExecutor = { _, _, _, _ -> error("unscoped execution") })
        }
        call("""{"goal":"first"}""")
        call("""{"goal":"read","await_result":false}""")
        call("""{"goal":"read","await_result":false}""", turnMeta("high").replace("call1", "second"))
        call("""{"goal":"read","await_result":true,"timeout_sec":120}""")
        call("""{"goal":"read"}""")
        call("""{"goal":"read","request_id":"explicit"}""")
        call("""{"goal":"read","await_result":false}""", turnMeta("low").replace("turn1", ""))
        assertEquals(listOf("none", "explicit", "none"), fast)
        assertEquals(4, dispatched.size)
        assertEquals(1, dispatched.distinct().size)
    }

    @Test fun explicitIdAndTrustedSingleOrderNeverCreateImplicitJobs() {
        val ids = SolEmbeddedAgentRuntime.AsyncScreenIds()
        val goal = "在虚拟屏打开 工具箱，依次点击 向左、向右，重复此顺序直到 进度 20。"
        fun resolve(fields: String, order: String? = null) = ids.resolve("a@1", "child", "r1",
            Json.parseToJsonElement("""{"goal":"$goal"$fields}""").jsonObject, order)
        assertNull(resolve(""","request_id":"chosen","await_result":false"""))
        assertNull(resolve(""","screen":"","await_result":false"""))
        assertNull(resolve(""","await_result":false""", goal))
        assertNull(resolve(""))
    }

    @Test fun explicitStepsKeepTheirOrderAcrossSplitAndDuplicateToolCalls() {
        for (text in listOf("打开设置，读取页面", "打开淘宝搜索耳机", "打开日历，读取页面，然后打开时钟，点击Timer，确认显示00")) {
            val request=SolEmbeddedAgentRuntime.ScreenRequest(text)
            assertTrue(text,request.atomic)
            assertTrue(request.claim("打开设置")==text)
            assertTrue(request.claim("读取页面")==null)
        }
        val project=SolEmbeddedAgentRuntime.ScreenRequest("分析项目并在手机上验证交互")
        assertFalse(project.atomic)
        assertTrue(project.claim("打开设置")=="打开设置")
        assertTrue(project.claim("打开时钟")=="打开时钟")
    }

    @Test fun timedViewingKeepsTheUsersCountAndIsDispatchedOncePerCliTurn() {
        val goal="打开抖音刷三个视频，每个视频刷三秒钟"
        val feed=SolEmbeddedAgentRuntime.ScreenRequest(goal)
        assertTrue(feed.claim("打开抖音")==goal)
        assertTrue(feed.claim("打开去哪儿查车票")==null)
        assertTrue(feed.claim(goal)==null)
        val other=SolEmbeddedAgentRuntime.ScreenRequest("先查车票再查地图")
        assertTrue(other.claim("查车票")=="查车票")
        assertTrue(other.claim("查地图")=="查地图")
    }

    @Test
    fun namespacedMcpToolsRoundTripAcrossChatProviders() {
        val request = Json.parseToJsonElement("""
            {"tools":[
              {"type":"function","name":"read"},
              {"type":"namespace","name":"mcp__phone","tools":[{"type":"function","name":"read"}]},
              {"type":"namespace","name":"mcp__${"a".repeat(70)}","tools":[{"type":"function","name":"read"}]}
             ],"input":[
              {"type":"function_call","name":"read","namespace":"mcp__phone","call_id":"a","arguments":"{}"},
              {"type":"function_call_output","call_id":"a","output":"ok"}
             ]}
        """).jsonObject
        val chat = SolEmbeddedAgentRuntime.translateResponsesRequestToChat(request, "model", "low")
        val names = chat.getValue("tools").jsonArray.map {
            it.jsonObject.getValue("function").jsonObject.getValue("name").jsonPrimitive.content
        }
        assertTrue(names.distinct().size == 3 && names.all { it.length <= 64 })
        assertTrue(names[0] == "read" && names[1] == "mcp__phone__read")
        assertTrue(chat.getValue("messages").jsonArray.all { names[1] in it.toString() })
        for (i in 1..2) {
            val reply = Json.parseToJsonElement("""
                {"choices":[{"message":{"tool_calls":[{"id":"a","function":{"name":"${names[i]}","arguments":"{}"}}]}}]}
            """).jsonObject
            val sse = SolEmbeddedAgentRuntime.buildResponsesSseFromChat(reply, request)
            val ns = if (i == 1) "mcp__phone" else "mcp__" + "a".repeat(70)
            assertTrue("\"namespace\":\"$ns\"" in sse && "\"name\":\"read\"" in sse)
        }
    }

    private fun replyWithPhoneTool(tools: String, name: String): String {
        val request = Json.parseToJsonElement("""{"tools":[$tools],"input":[]}""").jsonObject
        val reply = Json.parseToJsonElement("""
            {"choices":[{"message":{"tool_calls":[{"id":"a","function":{"name":"$name","arguments":"{}"}}]}}]}
        """).jsonObject
        return SolEmbeddedAgentRuntime.buildResponsesSseFromChat(reply, request)
    }

    @Test fun restoreShortScreenCallsOnlyForTheRegisteredSolBridge() {
        for (name in listOf("sol_vscreen_exec", "sol_task_bridge")) {
            val leaf = """{"type":"function","name":"$name"}"""
            val ns = """{"type":"namespace","name":"mcp__sol_bridge","tools":[$leaf]}"""
            val full = "mcp__sol_bridge__$name"
            val flat = """{"type":"function","name":"$full"}"""
            assertTrue("\"namespace\":\"mcp__sol_bridge\"" in replyWithPhoneTool(ns, name))
            assertTrue("\"name\":\"$full\"" in replyWithPhoneTool(flat, name))
            assertTrue("\"namespace\":\"mcp__sol_bridge\"" in replyWithPhoneTool(ns, full))
            val other = ns.replace("mcp__sol_bridge", "mcp__thirdparty")
            for (tools in listOf("", other, "$ns,$other", "$ns,$leaf", "$ns,$flat")) {
                val sse = replyWithPhoneTool(tools, name)
                assertFalse(tools, "\"namespace\":" in sse)
                assertTrue(tools, "\"name\":\"$name\"" in sse)
            }
            assertFalse("\"namespace\":" in replyWithPhoneTool(ns, "maybe_$name"))
        }
    }

    @Test fun mobileSystemActionsCannotBypassTheIsolatedWorker() {
        val actions = SolEmbeddedAgentRuntime.mobileOsActions
        assertTrue("open_url" in actions && "device_info" in actions)
        assertFalse("open_app" in actions || "run_phone_task" in actions)
        if (ai.sol.next.BuildConfig.SOL_CODEX_MOBILE) {
            val schema = SolEmbeddedAgentRuntime.buildMcpToolsList().map { it.jsonObject }
                .single { it["name"]?.jsonPrimitive?.content == "sol_os_action" }.toString()
            assertTrue("open_url" in schema && "sol_vscreen_exec" in schema)
            assertFalse("open_app" in schema || "run_phone_task" in schema)
        }
    }

    @Test fun mobileInstructionsRespectScreenAssignmentsDependenciesAndRejections() {
        val prompt = SolEmbeddedAgentRuntime.webOverrides(
            "deepseek-flash", "medium", 34567, java.io.File("workspace").absoluteFile,
        ).single { it.startsWith("developer_instructions=") }
        for (rule in listOf(
            "Codex CLI is the planner", "sol-android-phone", "desktop SDK, ADB, emulator, or Android Studio",
            "coordinator and remain accountable", "distinct role", "Screens do not share memory automatically",
            "Compare each receipt with its assigned goal", "synthesize the final answer yourself",
            "omit screen for automatic selection", "Never guess a screen ID",
            "sol_task_bridge inspect without IDs", "Honor explicit screen-to-goal assignments",
            "without asking the user to choose screen IDs",
            "available=true", "omit screen so the core atomically creates the exact next slot",
            "Never guess, skip, replace, reclaim", "within its supported capacity",
            "complete original phone instruction once per assigned goal", "each screen's own goal",
            "await_result=false for independent assignments", "wait for verified=true first",
            "read-only context", "Never resubmit on a lost acknowledgement", "submitted=false retryable=true",
            "helper is unavailable or dispatch is refused", "stop that attempt", "give one next step",
            "Never probe, bypass or repeat a phone task", "command lines, shell, processes, APKs, network",
        )) assertTrue(rule, rule in prompt)
        assertFalse("await the user's explicit choice", prompt.contains("await the user's explicit choice"))
    }

    @Test fun singleAppGuidanceKeepsTheFullGoalAndReservesInspectionForParallelWorkOrRecovery() {
        val prompt = SolEmbeddedAgentRuntime.webOverrides(
            "deepseek-flash", "medium", 34567, java.io.File("workspace").absoluteFile,
        ).single { it.startsWith("developer_instructions=") }
        for (rule in listOf(
            "main CLI calls sol_vscreen_exec directly with await_result=true",
            "Skip spawn_agent, preliminary inspect and planning calls",
            "returned request_id, latest single-use frame", "act directly without inspect, find or observe",
            "only observe or abort", "attach wait_for to the action in the same call",
            "If already loading use op=wait_for", "Never replay an uncertain action",
            "On verified completion skip further queries",
            "Keep dependent steps on one screen", "帮我查一下我的 QQ 等级 is a read-only app task",
            "帮我完成今天的 QQ 等级任务，不要领奖", "Never shorten it to 打开QQ",
            "Before parallel dispatch of independent goals, call sol_task_bridge inspect without IDs",
            "inspect the original request_id", "Never resubmit on a lost acknowledgement",
            "verified=true for the full requested outcome", "A launch receipt proves only that the app opened",
            "怎么在淘宝搜索耳机 without operating the phone",
        )) assertTrue(rule, rule in prompt)
        assertFalse("Before scheduling, call sol_task_bridge inspect" in prompt)
    }

    @Test fun screenStepPublishesBothAlternativeWaitFormsAndExplainsTheEvidence() {
        val tool = SolEmbeddedAgentRuntime.buildMcpToolsList().map { it.jsonObject }
            .single { it.getValue("name").jsonPrimitive.content == MobileScreenSteps.TOOL }
        val fields = tool.getValue("inputSchema").jsonObject.getValue("properties").jsonObject
        val nested = fields.getValue("wait_for").jsonObject.getValue("properties").jsonObject
        assertEquals(fields.getValue("any_text"), nested.getValue("any_text"))
        val docs = tool.getValue("description").jsonPrimitive.content
        for (rule in listOf("any_text", "matched_any", "one-based", "Never replay")) assertTrue(rule in docs)
        val action = Json.parseToJsonElement(docs.substringAfter("click/type/scroll/back ").substringBefore(". ")).jsonObject
        assertEquals("click", action.getValue("op").jsonPrimitive.content)
        assertEquals(JsonPrimitive(7), action.getValue("id"))
        assertEquals("搜索结果", ScreenCondition.parse(action.getValue("wait_for").jsonObject)?.text)
        val wait = Json.parseToJsonElement(docs.substringAfter("top-level fields ").substringBefore(". ")).jsonObject
        assertEquals("wait_for", wait.getValue("op").jsonPrimitive.content)
        val condition = ScreenCondition.parse(kotlinx.serialization.json.JsonObject(wait - "op"))
        assertEquals(listOf("搜索结果", "暂无结果"), condition?.anyText)
    }

    @Test fun screenToolsExposeAutonomousSchedulingAndPreserveExplicitAssignments() {
        val tools = SolEmbeddedAgentRuntime.buildMcpToolsList().map { it.jsonObject }
            .associateBy { it.getValue("name").jsonPrimitive.content }
        val task = tools.getValue("sol_task_bridge")
        val execute = tools.getValue("sol_vscreen_exec")
        val taskSchema = task.getValue("inputSchema").jsonObject
        assertEquals(listOf("op"), taskSchema.getValue("required").jsonArray.map { it.jsonPrimitive.content })
        val schema = execute.getValue("inputSchema").jsonObject
        val fields = schema.getValue("properties").jsonObject
        fun description(name: String) = fields.getValue(name).jsonObject.getValue("description").jsonPrimitive.content
        assertEquals(listOf("goal"), schema.getValue("required").jsonArray.map { it.jsonPrimitive.content })
        assertTrue("atomically creates the exact next slot" in task.getValue("description").jsonPrimitive.content)
        val scheduler = task.getValue("description").jsonPrimitive.content
        assertTrue("new single-app goal use sol_vscreen_exec directly" in scheduler)
        assertTrue("Inspect before parallel dispatch or to recover an uncertain receipt" in scheduler)
        assertFalse("Inspect before scheduling" in scheduler)
        assertTrue("without spawn_agent or preliminary inspect" in execute.getValue("description").jsonPrimitive.content)
        assertTrue("Never reduce a multi-step goal to opening the app" in description("goal"))
        assertTrue("direct MCP tool for Codex CLI scheduling" in execute.getValue("description").jsonPrimitive.content)
        assertTrue("Never bypass through shell" in execute.getValue("description").jsonPrimitive.content)
        assertTrue("read-only context" in description("goal"))
        for (rule in listOf("Omit to let the CLI scheduler", "atomically create the exact next slot",
            "within capacity", "Never guess an ID", "disturb an occupied screen")) {
            assertTrue(rule, rule in description("screen"))
        }
        assertNull(SolEmbeddedAgentRuntime.screenArgumentError(
            Json.parseToJsonElement("""{"screen":"2","request_id":"task_2"}""").jsonObject
        ))
    }

    @Test fun invalidExplicitArgumentsCannotSilentlySelectAnotherScreenOrCreateANewId() {
        fun valid(args: String) = SolEmbeddedAgentRuntime.screenArgumentError(Json.parseToJsonElement(args).jsonObject) == null
        assertTrue(valid("{}"))
        assertTrue(valid("""{"screen":2,"request_id":"r2"}"""))
        assertTrue(valid("""{"screen":"第 2 屏"}"""))
        for (raw in listOf("null", "false", "{}", "[]", "\"\"", "0", "-1")) {
            assertFalse(raw, valid("""{"screen":$raw}"""))
            assertFalse(raw, valid("""{"request_id":$raw}"""))
        }
    }

    @Test fun localResponsesProxyAcceptsBothCodexVersionedRouteForms() {
        for (path in listOf("/v1/responses", "/v1/responses?stream=true", "/v1/v1/responses", "/v1/v1/responses?stream=true"))
            assertTrue(path, SolEmbeddedAgentRuntime.isResponsesProxyPath(path))
        for (path in listOf("/responses", "/v1/chat/completions", "/v1/v1/responses/", "/v1/responses/extra"))
            assertFalse(path, SolEmbeddedAgentRuntime.isResponsesProxyPath(path))
    }

    @Test fun upstreamFailureCopyDoesNotEchoProviderPayloadsOrSecrets() {
        val message = SolEmbeddedAgentRuntime.upstreamFailureMessage(502)
        assertTrue("HTTP 502" in message)
        assertTrue("未自动重发" in message)
        assertFalse("Bearer" in message || "sk-" in message || "private" in message)
    }

    @Test fun sub2AstraUsesNativeTurnEffortAndRetainsExplicitChat() {
        val route = SolMeshClient.PrimaryRouteSnapshot(
            baseUrl = "https://relay.example.test/v1", model = "gpt-6.3-astra", apiKey = "", protocol = "sub2api",
        )
        assertTrue(SolEmbeddedAgentRuntime.shouldTryNativeResponsesPassThrough(route))
        assertFalse(SolEmbeddedAgentRuntime.shouldTryNativeResponsesPassThrough(route.copy(protocol = "openai")))
        for (level in listOf("low", "medium", "high", "xhigh", "max", "ultra", "persistent")) {
            val settings = SolEmbeddedAgentRuntime.webOverrides(route.model, level, 8765, java.io.File("/tmp/project"))
            assertTrue("model_reasoning_effort=\"$level\"" in settings)
        }
    }

    @Test
    fun customRelayPrefersResponsesAndHonorsExplicitChatEvenOnAnOfficialHost() {
        val customRelay = SolMeshClient.PrimaryRouteSnapshot(
            baseUrl = "https://relay.example.com/v1",
            model = "gpt-5.4",
            apiKey = "sk-test",
            protocol = "",
        )
        assertTrue(SolEmbeddedAgentRuntime.shouldTryNativeResponsesPassThrough(customRelay))

        val officialOpenAi = customRelay.copy(baseUrl = "https://api.openai.com/v1")
        assertTrue(SolEmbeddedAgentRuntime.shouldTryNativeResponsesPassThrough(officialOpenAi))
        assertFalse(SolEmbeddedAgentRuntime.shouldTryNativeResponsesPassThrough(officialOpenAi.copy(protocol = "openai_chat")))

        val explicitResponses = customRelay.copy(protocol = "openai_responses")
        assertTrue(SolEmbeddedAgentRuntime.shouldTryNativeResponsesPassThrough(explicitResponses))
    }

    @Test
    fun buildResponsesSseFromChatHandlesArrayContentParts() {
        val payload = Json.parseToJsonElement(
            """
            {
              "choices": [
                {
                  "message": {
                    "role": "assistant",
                    "content": [
                      { "type": "text", "text": "最终行程报告：" },
                      { "type": "text", "text": "南通到北京 G888 ￥520" }
                    ]
                  }
                }
              ],
              "usage": { "prompt_tokens": 120, "completion_tokens": 45 }
            }
            """.trimIndent(),
        ).jsonObject
        val sse = SolEmbeddedAgentRuntime.buildResponsesSseFromChat(payload)
        assertTrue("Array content parts must be extracted into SSE output", sse.contains("最终行程报告："))
        assertTrue("Second text part must also be preserved", sse.contains("G888"))
    }

    @Test
    fun antiBotFetchDetectorIgnoresLegitimateArticlesAndFlagsChallengePages() {
        // Legitimate articles discussing robots, Cloudflare, or CAPTCHA must NOT false-positive!
        val legitCloudflare = "Cloudflare Workers architecture guide explains edge caching, DNS routing, CAPTCHA design history, and modern robot navigation benchmarks in detail. "
        assertFalse(
            SolEmbeddedAgentRuntime.looksLikeAntiBotBlockedWebFetch(
                "https://blog.example.com/cloudflare-robots-captcha-history",
                legitCloudflare,
            ),
        )
        val longLegit = "Just a moment of reflection on web security: " + "Detailed technical analysis. ".repeat(60)
        assertFalse(
            SolEmbeddedAgentRuntime.looksLikeAntiBotBlockedWebFetch(
                "https://docs.example.com/security",
                longLegit,
            ),
        )

        // Real anti-bot challenges, fetch failures, and empty OTA shells MUST be detected!
        assertTrue(
            SolEmbeddedAgentRuntime.looksLikeAntiBotBlockedWebFetch(
                "https://www.ctrip.com/flights",
                "Just a moment... Checking your browser before accessing ctrip.com",
            ),
        )
        assertTrue(
            SolEmbeddedAgentRuntime.looksLikeAntiBotBlockedWebFetch(
                "https://example.com/page",
                "读取网页失败或该地址不支持直接抓取：https://example.com/page",
            ),
        )
        assertTrue(
            SolEmbeddedAgentRuntime.looksLikeAntiBotBlockedWebFetch(
                "https://flights.ctrip.com/online/list/oneway-hmi-ckg",
                "<html><body>Loading...</body></html>",
            ),
        )
        assertFalse(
            "A short valid OTA quote must remain usable",
            SolEmbeddedAgentRuntime.looksLikeAntiBotBlockedWebFetch(
                "https://hotel.example.test/room",
                "双人标准间 · 2026-12-26 入住 · 一晚 ¥468/晚 · 含早 · 不可取消",
            ),
        )
        assertTrue(
            "A CAPTCHA stays blocked even when the interstitial repeats an amount",
            SolEmbeddedAgentRuntime.looksLikeAntiBotBlockedWebFetch(
                "https://hotel.example.test/room",
                "访问前请完成安全验证 CAPTCHA。页面示例价 ¥468。",
            ),
        )
    }
}
