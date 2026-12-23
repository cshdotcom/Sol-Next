// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.superapp.SolCcSwitchStore.ProviderProfile
import java.io.IOException
import java.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class MobileShareChatTest {
    private val profile = ProviderProfile(
        id = "vision", name = "Test", kind = "custom", baseUrl = "https://vision.invalid/v1",
        apiKey = "test-fixture-only", visionModel = "gpt-4o", chatModel = "must-not-be-used",
    )
    private val jpeg = "current-frame-only".toByteArray()

    @Test fun locationInstructionsAreOptInForAllVisionFormats() {
        for (protocol in listOf("openai", "responses", "anthropic", "gemini")) {
            val route = ShareVision.route(profile.copy(protocol = protocol))!!
            fun body(query: String): String {
                val request = route.request(emptyList(), query, jpeg)
                return Buffer().also { request.body!!.writeTo(it) }.readUtf8()
            }
            assertTrue("[[SOL_BOX:" in body("接下来该点哪里？"))
            assertTrue("[[SOL_BOX:" !in body("帮我念一下画面上的文字。"))
            assertTrue("[[SOL_BOX:" !in body("只用文字告诉我菜单在哪里。"))
        }
        assertTrue(ShareGuide.requested("Where is the menu?"))
        assertTrue(ShareGuide.requested("请指出位置"))
        assertFalse(ShareGuide.requested("不要画框，告诉我点哪个"))
    }

    @Test fun annotationRequiresOneStrictTrailingNormalizedBoxAndARealAnswer() {
        val q = "按钮在哪里？"
        val marker = "[[SOL_BOX:0,15,920,1000]]"
        val good = ShareGuide.parse(q, "在左下方。\r\n$marker\n")
        assertEquals("在左下方。", good.text)
        assertEquals(ShareGuide.Box(0, 15, 920, 1000), good.box)
        for (invalid in listOf(
            "-1,2,3,4", "0,5,1001,10", "10,40,10,61", "8,5,7,10", "10,31,55,31",
            "1,2,3", "1,2,3,4,5", "1,2,3.2,4", "1,2,03,4", "1, 2,3,4", "1e0,2,3,4",
            "1,2,123456789123456789,4", "1,2,NaN,4",
        )) {
            val result = ShareGuide.parse(q, "文字\n[[SOL_BOX:$invalid]]")
            assertEquals("文字", result.text)
            assertNull(result.box)
        }
        for (raw in listOf("答复\n$marker\n$marker", "答复\n$marker\n其他内容", "文字$marker", marker)) {
            val result = ShareGuide.parse(q, raw)
            assertNull(result.box)
            assertFalse(result.text.contains("SOL_BOX"))
        }
        assertNull(ShareGuide.parse("描述画面", "在右侧。\n$marker").box)
    }

    @Test fun thumbnailsRespectPortraitLandscapeAndNativeSize() {
        assertEquals(260 to 520, ShareGuide.thumbnailSize(800, 1600))
        assertEquals(520 to 260, ShareGuide.thumbnailSize(1600, 800))
        assertEquals(320 to 240, ShareGuide.thumbnailSize(320, 240))
        assertEquals(1 to 520, ShareGuide.thumbnailSize(1, 1600))
        assertTrue(runCatching { ShareGuide.thumbnailSize(-1, 120) }.isFailure)
    }

    @Test fun missingVisualSlotDoesNotInheritChatOrAnUnconfiguredCloudProvider() {
        assertNull(ShareVision.route(null))
        assertNull(ShareVision.route(profile.copy(visionModel = "")))
        assertNull(ShareVision.route(profile.copy(apiKey = "")))
        assertNull(ShareVision.route(profile.copy(visionModel = "o1-mini")))
        assertNull(ShareVision.route(profile.copy(baseUrl = "https://api.newapi.example/v1")))
        assertNull(ShareVision.route(profile.copy(baseUrl = "https://vision.invalid/v2/trial/v1")))
        assertNull(ShareVision.route(profile.copy(baseUrl = "https://user:secret@vision.invalid/v1")))
        assertNotNull(ShareVision.route(profile.copy(apiKey = "", baseUrl = "http://127.0.0.1:8901/v1")))
    }

    @Test fun wireFormatsSendOneCurrentImageAndOnlyRecentTextWithoutTools() {
        val history = (0..3).map { "previous-user-$it" to "previous-assistant-$it" }
        val frame = Base64.getEncoder().encodeToString(jpeg)
        val formats = mapOf(
            "openai" to "/v1/chat/completions",
            "openai_responses" to "/v1/responses",
            "anthropic" to "/v1/messages",
            "gemini" to "/v1/models/gpt-4o:generateContent",
            "sub2api" to "/v1/chat/completions",
            "newapi" to "/v1/chat/completions",
        )
        for ((protocol, path) in formats) {
            val route = checkNotNull(ShareVision.route(profile.copy(protocol = protocol)))
            val req = route.request(history, "画面上有什么？", jpeg)
            assertEquals(path, req.url.encodedPath)
            val body = Buffer().also { req.body!!.writeTo(it) }.readUtf8()
            assertEquals(2, body.split(frame).size)
            assertTrue("previous-user-1" in body && "previous-assistant-3" in body)
            assertTrue("previous-user-0" !in body && "must-not-be-used" !in body)
            assertTrue("\"tools\"" !in body && profile.apiKey !in body && profile.apiKey !in req.url.toString())
            when (protocol) {
                "gemini" -> {
                    assertTrue("\"inlineData\"" in body && "\"role\":\"model\"" in body)
                    assertEquals(profile.apiKey, req.header("x-goog-api-key"))
                }
                "anthropic" -> {
                    assertTrue("\"type\":\"base64\"" in body)
                    assertEquals(profile.apiKey, req.header("x-api-key"))
                }
                "openai_responses" -> assertTrue("\"store\":false" in body && "\"input_image\"" in body)
                else -> assertEquals("Bearer " + profile.apiKey, req.header("Authorization"))
            }
        }
    }

    @Test fun extractsAnswersWithoutThinkingOrCommands() {
        fun parse(protocol: String, body: String) = ShareVision.route(profile.copy(protocol = protocol))!!.parse(body)
        assertEquals("answer", parse("openai", """{"choices":[{"message":{"content":"<think>hidden</think>answer"}}]}"""))
        assertEquals("answer", parse("anthropic", """{"content":[{"type":"thinking","text":"hidden"},{"type":"text","text":"answer"}]}"""))
        assertEquals("answer", parse("gemini", """{"candidates":[{"content":{"parts":[{"thought":true,"text":"hidden"},{"text":"answer"}]}}]}"""))
        assertEquals("answer", parse("responses", """{"output":[{"type":"message","content":[{"type":"output_text","text":"answer"}]}]}"""))
        assertNull(parse("openai", """{"choices":[{"message":{"tool_calls":[{"name":"click"}]}}]}"""))
        assertNull(parse("anthropic", """{"content":[{"type":"tool_use","name":"click"}]}"""))
    }

    @Test fun contextIsBoundToLoginShareAndEndpointAndIgnoresLateReplies() {
        val memory = ShareChatMemory()
        val owner = "user" to 100L
        fun begin(job: Job, id: Long = 1, account: Pair<String, Long> = owner, target: String = "A") =
            memory.begin(job, id, account, target)
        repeat(4) { index ->
            val job = Job()
            begin(job)
            memory.remember(job, "q$index", "a$index")
            memory.finish(job)
            job.complete()
        }
        val old = Job()
        assertEquals(listOf("q1", "q2", "q3"), begin(old).map { it.first })
        val live = Job()
        assertTrue(begin(live, id = 2).isEmpty())
        assertTrue(old.isCancelled)
        assertTrue(runCatching { memory.remember(old, "late", "late") }.exceptionOrNull() is CancellationException)
        memory.invalidate(old)
        assertTrue(live.isActive)
        memory.remember(live, "q", "a")
        val login = Job()
        assertTrue(begin(login, id = 2, account = "user" to 101L).isEmpty())
        memory.remember(login, "new", "new")
        val changed = Job()
        assertTrue(begin(changed, id = 2, account = "user" to 101L, target = "B").isEmpty())
        memory.clear()
        assertTrue(changed.isCancelled)
    }

    @Test fun cancellationClosesTheRequestAndErrorsNeverEchoProviderOutput() = runBlocking {
        val route = ShareVision.route(profile)!!
        val req = route.request(emptyList(), "test", jpeg)
        val delegate = OkHttpClient().newCall(req)
        lateinit var callback: Callback
        // No actual transport is started.
        val call = object : Call by delegate {
            override fun enqueue(responseCallback: Callback) { callback = responseCallback }
        }
        val pending = async(start = CoroutineStart.UNDISPATCHED) { route.send(call) }
        pending.cancel()
        assertTrue(delegate.isCanceled())
        callback.onFailure(call, IOException("late provider error"))
        pending.join()
        val failed = async(start = CoroutineStart.UNDISPATCHED) { route.send(call) }
        callback.onResponse(call, Response.Builder().request(req).protocol(Protocol.HTTP_1_1)
            .code(401).message("denied").body(("private: " + profile.apiKey).toResponseBody()).build())
        val reply = failed.await()
        assertFalse(reply.ok)
        assertTrue("授权" in reply.text && profile.apiKey !in reply.text && "private" !in reply.text)
    }
}
