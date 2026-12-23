package ai.sol.next.dsh

import ai.sol.next.core.agent.FocusedInputSnapshot
import ai.sol.next.core.agent.UiBounds
import ai.sol.next.core.agent.UiElement
import ai.sol.next.core.agent.UiSnapshot
import ai.sol.next.core.net.SolMeshClient
import ai.sol.next.superapp.ExpenseCsvAudit
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.*
import org.junit.Test

class DshToolsTest {
    private fun args(raw: String = "{}") = Json.parseToJsonElement(raw).jsonObject

    @Test fun turnCapabilitiesAndUtf16Offsets() = runBlocking {
        val input = "a".repeat(15999) + "🌏中"
        val tools = DshTools(input)
        val file = args("""{"name":"attachment.txt"}""")
        val first = tools.execute("sol_read_file", file)
        assertTrue(first.ok)
        assertTrue(first.evidence.endsWith("nextOffset=15999"))
        val second = tools.execute("sol_read_file", args("""{"name":"attachment.txt","offset":15999}"""))
        assertEquals(input, first.content + second.content)
        assertFalse(second.evidence.contains("nextOffset"))
        assertFalse(DshTools().execute("sol_read_file", file).ok)
        assertFalse(tools.execute("sol_read_file", args("""{"name":"../attachment.txt"}""")).ok)
        assertFalse(tools.execute("sol_task_bridge", args()).ok)
    }

    @Test fun unverifiedOutputIsNotReportedOrRetried() = runBlocking {
        var writes = 0
        val tools = DshTools(approve = { _, _ -> true }, save = { name, _, _ ->
            writes++
            DshArtifact(name, "version") { "wrong" }
        }, onArtifact = { fail("an unverified result was exposed") })
        val write = args("""{"name":"report.md","content":"original"}""")
        repeat(2) { assertFalse(tools.execute("sol_write_file", write).ok) }
        assertFalse(tools.execute("sol_read_file", args("""{"name":"report.md"}""")).ok)
        assertEquals(1, writes)
    }

    @Test fun csvIsRectangularEscapedAndAuditedBeforeSharing() = runBlocking {
        val published = mutableListOf<String>()
        var approvals = 0
        var mime = ""
        val tools = DshTools(approve = { _, _ -> approvals++; true }, save = { name, text, type ->
            mime = type
            DshArtifact("saved-$name", "v1") { text }
        }, onArtifact = { published += it })
        val write = "sol_write_table"
        assertFalse(tools.execute(write, args("""{"name":"a.csv","rows":[["a","b"],["x"]]}""")).ok)
        assertFalse(tools.execute(write, args("""{"name":"../a.csv","rows":[["amount"]]}""")).ok)
        assertFalse(tools.execute("sol_write_file", args("""{"name":"bad.csv","content":"a,b"}""")).ok)
        assertEquals(0, approvals)
        val request = args("""{"name":"output.csv","rows":[["name","amount","currency"],["a,\"x\"\ny","-10.5","USD"],["=1+2","11.75","USD"]]}""")
        val result = tools.execute(write, request)
        assertTrue(result.ok)
        assertEquals("text/csv", mime)
        assertEquals(listOf("saved-output.csv"), published)
        val file = args("""{"name":"output.csv"}""")
        val parsed = ExpenseCsvAudit.parse(tools.execute("sol_read_file", file).content)
        assertEquals("a,\"x\"\ny", parsed[1][0])
        assertEquals("'=1+2", parsed[2][0])
        val audit = tools.execute("sol_audit_csv", file)
        assertTrue(audit.ok && "1.25" in audit.content && "USD" in audit.content)
        assertFalse(tools.execute(write, request).ok)
        assertEquals(1, approvals)
    }

    private class Display : DshDisplay {
        var launches = 0
        var clicks = 0
        var searches = 0
        var resultReady = false
        var screen = UiSnapshot(
            snapshotId = 1, displayId = 7, pkg = "test.reader", elements = listOf(
                UiElement(5, "button", "History", bounds = UiBounds(10, 10, 50, 50), clickable = true),
                UiElement(6, "button", "付款", bounds = UiBounds(20, 60, 50, 90), clickable = true),
                UiElement(7, "input", "secret", editable = true, value = "secret", bounds = UiBounds(5, 95, 50, 110)),
            )
        )
        override fun resolve(app: String) = if (app == "reader") "test.reader" to "Reader" else null
        override suspend fun launch(pkg: String): Boolean { launches++; return true }
        override suspend fun read(pkg: String): UiSnapshot {
            val current = screen
            if (resultReady) {
                resultReady = false
                val query = screen.elements.single()
                screen = screen.copy(elements = listOf(query, query.copy(
                    id = 6, label = query.label + " · results", bounds = UiBounds(10, 110, 150, 200),
                    resourceId = "product_title"
                )))
            }
            return current
        }
        override suspend fun search(pkg: String, query: String): Boolean {
            searches++
            screen = screen.copy(activity = "SearchResults", elements = listOf(screen.elements.first().copy(label = query)))
            resultReady = true
            return true
        }
        override suspend fun click(pkg: String, id: Int): Boolean {
            clicks++
            screen = screen.copy(activity = "History")
            return true
        }
        override suspend fun scroll(pkg: String, direction: String) = false
        override fun close() {}
    }

    private val open = args("""{"app":"reader"}""")
    private val click = args("""{"action":"click","snapshot":"1","id":5}""")

    @Test fun oneShotPhoneActionsNeedApprovalAndAFreshSnapshot() = runBlocking {
        val display = Display()
        var allow = false
        var changeDuringApproval = false
        val tools = DshTools(phone = DshPhone(display) { _, _ ->
            if (changeDuringApproval) display.screen = display.screen.copy(activity = "Other")
            allow
        })
        assertFalse(tools.execute("sol_phone_open_app", open).ok)
        assertEquals(0, display.launches)
        allow = true
        val observed = tools.execute("sol_phone_open_app", open)
        assertTrue(observed.ok && "display=7" in observed.evidence && "secret" !in observed.content)
        changeDuringApproval = true
        assertFalse(tools.execute("sol_phone_action", click).ok)
        assertEquals(0, display.clicks)
        changeDuringApproval = false
        assertTrue(tools.execute("sol_phone_observe", args()).ok)
        val now = args("""{"action":"click","snapshot":"2","id":5}""")
        assertTrue(tools.execute("sol_phone_action", now).ok)
        assertFalse(tools.execute("sol_phone_action", now).ok)
        assertEquals(1, display.clicks)
        assertTrue(tools.execute("sol_phone_observe", args()).ok)
        val found = tools.execute("sol_phone_search", args("""{"query":"books"}"""))
        assertTrue(found.ok && "books · results" in found.content)
        assertEquals(1, display.searches)
    }

    @Test fun refusesSensitiveButtonsPasswordsAndWrongDisplays() = runBlocking {
        val display = Display()
        val tools = DshTools(phone = DshPhone(display) { _, _ -> true })
        assertTrue(tools.execute("sol_phone_open_app", open).ok)
        assertFalse(tools.execute("sol_phone_action", args("""{"action":"click","snapshot":"1","id":6}""")).ok)
        assertEquals(0, display.clicks)
        val screen = display.screen
        for (other in listOf(
            screen.copy(displayId = 0),
            screen.copy(pkg = "other.app"),
            screen.copy(focusedInput = FocusedInputSnapshot(isPassword = true))
        )) {
            display.screen = other
            val result = tools.execute("sol_phone_observe", args())
            assertFalse(result.ok)
            assertFalse("History" in result.content)
        }
    }

    private val http = OkHttpClient.Builder().callTimeout(5, TimeUnit.SECONDS).build()

    private fun request(relay: DshModelRelay, native: Boolean = true): String {
        val wire = buildJsonObject {
            put("model", relay.model)
            put("stream", true)
            putJsonArray("messages") { add(args("""{"role":"user","content":"go"}""")) }
            if (native) putJsonArray("tools") {
                add(args("""{"type":"function","function":{"name":"todo_write"}}"""))
            }
        }
        val call = Request.Builder().url(relay.url + "/chat/completions")
            .header("Authorization", "Bearer " + relay.capability)
            .post(wire.toString().toRequestBody("application/json".toMediaType())).build()
        return http.newCall(call).execute().use { it.body!!.string() }
    }

    private val write = SolMeshClient.ToolCall("W", "sol_write_file", """{"name":"report.md","content":"done"}""")

    @Test fun toolContinuationHasEvidenceAndNeverReplaysWritesOrExposesLocalCallsToHost() {
        var saves = 0
        var approvals = 0
        val tools = DshTools(approve = { _, _ -> approvals++; true }, save = { name, text, _ ->
            saves++
            DshArtifact(name, "version") { text }
        })
        var turn = 0
        val drafts = mutableListOf<String>()
        dshToolRelay(tools, onPreview = { drafts.add(it) }) { messages, schemas, emit ->
            if (schemas.isEmpty()) {
                check(messages.size == 1)
                DshReply(calls = listOf(write))
            } else {
                check("sol_write_file" in schemas.toString() && "todo_write" in schemas.toString())
                when (++turn) {
                    1 -> {
                        emit("draft")
                        DshReply(text = "draft", calls = listOf(write))
                    }
                    2 -> {
                        check(messages.last().toolCallId == "W" && messages.last().content.contains("sha256="))
                        DshReply(calls = listOf(write))
                    }
                    3 -> DshReply(calls = listOf(SolMeshClient.ToolCall("N", "todo_write", "{}")))
                    else -> DshReply(text = "final")
                }
            }
        }.use { relay ->
            assertTrue(request(relay, native = false).contains("\"error\""))
            assertEquals(0, saves)
            val nativeCall = request(relay)
            assertTrue("todo_write" in nativeCall)
            assertFalse("sol_write_file" in nativeCall || "draft" in nativeCall)
            assertTrue("final" in request(relay))
            assertEquals(listOf("draft"), drafts)
            assertEquals(1, saves)
            assertEquals(1, approvals)
        }
    }

    @Test fun stopInterruptsSuspendedApprovalBeforeClosingTheHostStream() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        var writes = 0
        val tools = DshTools(approve = { _, _ ->
            started.complete(Unit)
            try { awaitCancellation() } finally { cancelled.complete(Unit) }
        }, save = { _, _, _ -> writes++; error("unexpected write") })
        val relay = dshToolRelay(tools) { _, _, _ -> DshReply(calls = listOf(write)) }
        val call = async(Dispatchers.IO) { runCatching { request(relay) } }
        try {
            withTimeout(3500) {
                started.await()
                relay.stopAccepting()
                cancelled.await()
                assertTrue(call.isActive)
            }
        } finally {
            relay.close()
        }
        // Connection-close framing may look like ordinary EOF to the HTTP client.
        val stream = call.await().getOrNull().orEmpty()
        assertFalse("[DONE]" in stream || "\"finish_reason\":\"stop\"" in stream)
        assertEquals(0, writes)
    }
}
