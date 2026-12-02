package ai.sol.next.core.net

import ai.sol.next.core.frontier.SolDeepResearchEngine
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class SolNetworkAndStreamResilienceTest {

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it) }

    @Test
    fun sseParserPreservesSplitMultibyteUtf8ReasoningFragmentedToolCallsAndTrailingUsage() = runBlocking {
        val ssePayload = buildString {
            append("data: {\"choices\":[{\"delta\":{\"reasoning_content\":\"先检查屏幕状态，\"}}]}\n\n")
            append("data: {\"choices\":[{\"delta\":{\"reasoning_content\":\"再执行点击🚀\"}}]}\n\n")
            append("data: {\"choices\":[{\"delta\":{\"content\":\"好的，正在打开微信搜索张三🚀\"}}]}\n\n")
            append("data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_alpha\",\"type\":\"function\",\"function\":{\"name\":\"os_click\",\"arguments\":\"\"}}]}}]}\n\n")
            append("data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"function\":{\"name\":\"_text\",\"arguments\":\"{\\\"que\"}}]}}]}\n\n")
            append("data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\"ry\\\":\\\"微\"}}]}}]}\n\n")
            append("data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\"信搜索张三🚀\\\"}\"}}]}}]}\n\n")
            append("data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"tool_calls\"}]}\n\n")
            // Trailing usage chunk AFTER finish_reason MUST NOT be dropped!
            append("data: {\"choices\":[],\"usage\":{\"prompt_tokens\":412,\"completion_tokens\":87}}\n\n")
            append("data: [DONE]\n\n")
        }
        val srv = MockWebServer()
        // Throttle to tiny 7-byte chunks so 3-byte CJK & 4-byte emoji UTF-8 sequences are split across TCP chunks!
        srv.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream; charset=utf-8")
                .setChunkedBody(ssePayload, 7),
        )
        srv.start()
        try {
            val mesh = SolMeshClient(
                routerBaseUrl = "",
                deepseekBaseUrl = srv.url("/v1").toString().trimEnd('/'),
                deepseekApiKey = "sk-unit-fake-utf8-key-00001",
                hedgedRacingEnabledProvider = { false },
            )
            val streamed = StringBuilder()
            val comp = mesh.streamChat(
                messages = listOf(SolMeshClient.ChatMessage("user", "搜索张三")),
                onToken = { streamed.append(it) },
            )
            assertEquals("好的，正在打开微信搜索张三🚀", comp.text)
            assertEquals(comp.text, streamed.toString())
            assertFalse("Must never produce UTF-8 replacement chars", comp.text.contains('\uFFFD'))
            assertEquals("先检查屏幕状态，再执行点击🚀", comp.reasoningContent)
            assertEquals(1, comp.toolCalls.size)
            assertEquals("call_alpha", comp.toolCalls[0].id)
            assertEquals("os_click_text", comp.toolCalls[0].name)
            assertEquals("""{"query":"微信搜索张三🚀"}""", comp.toolCalls[0].argumentsJson)
            assertEquals("Trailing usage chunk after finish_reason must be captured", 412L, comp.promptTokens)
            assertEquals("Trailing completion usage must be captured", 87L, comp.completionTokens)
        } finally {
            srv.shutdown()
        }
    }

    @Test
    fun sseParserHandlesMultipleToolCallsWithoutIndexAndBatchExtractorIgnoresDslInsideStrings() = runBlocking {
        val ssePayload = buildString {
            append("data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"id\":\"tc_1\",\"type\":\"function\",\"function\":{\"name\":\"os_open_app\",\"arguments\":\"{\\\"query\\\":\\\"设置\\\"}\"}}]}}]}\n\n")
            append("data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"id\":\"tc_2\",\"type\":\"function\",\"function\":{\"name\":\"os_click_text\",\"arguments\":\"{\\\"query\\\":\\\"电池\\\"}\"}}]}}]}\n\n")
            append("data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"tool_calls\"}]}\n\n")
            append("data: [DONE]\n\n")
        }
        val srv = MockWebServer()
        srv.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream; charset=utf-8")
                .setBody(ssePayload),
        )
        srv.start()
        try {
            val mesh = SolMeshClient(
                routerBaseUrl = "",
                deepseekBaseUrl = srv.url("/v1").toString().trimEnd('/'),
                deepseekApiKey = "sk-unit-fake-multi-tc-00002",
                hedgedRacingEnabledProvider = { false },
            )
            val comp = mesh.streamChat(messages = listOf(SolMeshClient.ChatMessage("user", "看电池")))
            assertEquals(2, comp.toolCalls.size)
            assertEquals("tc_1", comp.toolCalls[0].id)
            assertEquals("os_open_app", comp.toolCalls[0].name)
            assertEquals("""{"query":"设置"}""", comp.toolCalls[0].argumentsJson)
            assertEquals("tc_2", comp.toolCalls[1].id)
            assertEquals("os_click_text", comp.toolCalls[1].name)
            assertEquals("""{"query":"电池"}""", comp.toolCalls[1].argumentsJson)
        } finally {
            srv.shutdown()
        }

        // `"dsl"` embedded inside a JSON string value MUST NOT hijack JSON `"steps"` extraction!
        val jsonWithDslText = """{"steps":[{"tool":"os_type_text","text":"note \"dsl\":\"o 微信;\""},{"tool":"os_click_text","query":"发送"}]}"""
        val steps = SolStreamActionExtractor.extractCompletedBatchSteps(jsonWithDslText)
        assertEquals(2, steps.size)
        assertTrue(steps[0].contains("os_type_text"))
        assertTrue(steps[1].contains("os_click_text"))
    }

    @Test
    fun transient429And503RetryCleanlyBeforeFirstTokenWithoutDuplicatingTokens() = runBlocking {
        val attempts = AtomicInteger(0)
        val srv = MockWebServer()
        srv.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (attempts.incrementAndGet()) {
                    1 -> MockResponse()
                        .setResponseCode(429)
                        .setHeader("Retry-After", "0.1")
                        .setBody("""{"error":{"message":"rate limit"}}""")
                    2 -> MockResponse()
                        .setResponseCode(503)
                        .setBody("""{"error":{"message":"temporarily overloaded"}}""")
                    else -> MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "text/event-stream; charset=utf-8")
                        .setBody(
                            "data: {\"choices\":[{\"delta\":{\"content\":\"重试成功！\"}}]}\n\n" +
                                "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n" +
                                "data: [DONE]\n\n",
                        )
                }
            }
        }
        srv.start()
        try {
            val mesh = SolMeshClient(
                routerBaseUrl = "",
                deepseekBaseUrl = srv.url("/v1").toString().trimEnd('/'),
                deepseekApiKey = "sk-unit-fake-retry-00003",
                hedgedRacingEnabledProvider = { false },
                transientRetryBaseDelayMs = 40L,
            )
            val chunks = mutableListOf<String>()
            val comp = mesh.streamChat(
                messages = listOf(SolMeshClient.ChatMessage("user", "测试重试")),
                onToken = { chunks += it },
            )
            assertEquals(3, attempts.get())
            assertEquals("重试成功！", comp.text)
            assertEquals(listOf("重试成功！"), chunks)
        } finally {
            srv.shutdown()
        }
    }

    @Test
    fun midStreamTruncationAfterTokenEmissionNeverDuplicatesTokensViaRetryOrFailover() = runBlocking {
        val primaryHits = AtomicInteger(0)
        val backupHits = AtomicInteger(0)
        val primarySrv = MockWebServer()
        val backupSrv = MockWebServer()
        primarySrv.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                primaryHits.incrementAndGet()
                // Emits partial content and drops EOF without [DONE] or finish_reason
                return MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "text/event-stream; charset=utf-8")
                    .setBody("data: {\"choices\":[{\"delta\":{\"content\":\"半截内容\"}}]}\n\n")
            }
        }
        backupSrv.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                backupHits.incrementAndGet()
                return MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "text/event-stream; charset=utf-8")
                    .setBody(
                        "data: {\"choices\":[{\"delta\":{\"content\":\"重复内容\"}}]}\n\n" +
                            "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n" +
                            "data: [DONE]\n\n",
                    )
            }
        }
        primarySrv.start()
        backupSrv.start()
        try {
            val mesh = SolMeshClient(
                routerBaseUrl = backupSrv.url("/v1").toString().trimEnd('/'),
                routerToken = "fake-router-tok",
                deepseekBaseUrl = primarySrv.url("/v1").toString().trimEnd('/'),
                deepseekApiKey = "sk-unit-fake-nodup-00004",
                hedgedRacingEnabledProvider = { false },
                transientRetryBaseDelayMs = 20L,
            )
            val received = mutableListOf<String>()
            var threwIo = false
            try {
                mesh.streamChat(
                    messages = listOf(SolMeshClient.ChatMessage("user", "测试断流不重复")),
                    onToken = { received += it },
                )
                fail("Expected IOException on truncated SSE stream")
            } catch (t: Throwable) {
                if (t is AssertionError) throw t
                threwIo = generateSequence(t) { it.cause }.any { it is java.io.IOException }
            }
            assertTrue("Truncated SSE stream must fail with IOException cause", threwIo)
            assertEquals("Must not retry primary after token already emitted", 1, primaryHits.get())
            assertEquals("Must not failover to backup after token already emitted", 0, backupHits.get())
            assertEquals(listOf("半截内容"), received)
        } finally {
            primarySrv.shutdown()
            backupSrv.shutdown()
        }
    }

    @Test
    fun stalledSseSocketFailsWithinReadTimeoutInsteadOfHangingForever() = runBlocking {
        val srv = MockWebServer()
        srv.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream; charset=utf-8")
                .setHeadersDelay(3, TimeUnit.SECONDS)
                .setBody("data: [DONE]\n\n"),
        )
        srv.start()
        try {
            val mesh = SolMeshClient(
                routerBaseUrl = "",
                deepseekBaseUrl = srv.url("/v1").toString().trimEnd('/'),
                deepseekApiKey = "sk-unit-fake-stall-00005",
                hedgedRacingEnabledProvider = { false },
                transientRetryBaseDelayMs = 20L,
                streamReadTimeoutMs = 1_000L,
            )
            val t0 = System.nanoTime()
            var timedOut = false
            try {
                mesh.streamChat(messages = listOf(SolMeshClient.ChatMessage("user", "测试超时")))
                fail("Expected read timeout on stalled socket")
            } catch (t: Throwable) {
                if (t is AssertionError) throw t
                timedOut = generateSequence(t) { it.cause }.any { it is java.io.IOException }
            }
            assertTrue("Expected IOException/timeout cause on stalled socket", timedOut)
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
            assertTrue("Stalled socket should fail promptly (< 6s), took ${elapsedMs}ms", elapsedMs < 6_000L)
        } finally {
            srv.shutdown()
        }
    }

    @Test
    fun apiKeysNeverLeakInErrorsAndCircuitScorerResetsCooldownsOnNetworkHandoff() = runBlocking {
        val fakeSecret = "sk-unit-super-secret-998877665544"
        val srv = MockWebServer()
        srv.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                // Hostile provider echoing API key verbatim in error body!
                return MockResponse()
                    .setResponseCode(401)
                    .setHeader("Content-Type", "application/json")
                    .setBody("""{"error":{"message":"Incorrect API key provided: $fakeSecret"}}""")
            }
        }
        srv.start()
        try {
            val mesh = SolMeshClient(
                routerBaseUrl = "",
                deepseekBaseUrl = srv.url("/v1").toString().trimEnd('/'),
                deepseekApiKey = fakeSecret,
                hedgedRacingEnabledProvider = { false },
            )
            val (ok, testMsg) = mesh.testPrimaryConnection()
            assertFalse(ok)
            assertFalse("testPrimaryConnection must never leak API key: $testMsg", testMsg.contains(fakeSecret))

            try {
                mesh.quickChat("sys", "hello")
                fail("Expected 401 failure")
            } catch (t: Throwable) {
                val raw = generateSequence(t) { it.cause }.mapNotNull { it.message }.joinToString(" | ")
                val friendly = SolMeshClient.friendlyErrorMessage(t)
                assertFalse("Raw exception chain must never leak API key: $raw", raw.contains(fakeSecret))
                assertFalse("Friendly error must never leak API key: $friendly", friendly.contains(fakeSecret))
            }
        } finally {
            srv.shutdown()
        }

        // Circuit scorer: fail-open soonest cooldown + Wi-Fi <-> 5G resetCooldowns()
        val clock = AtomicLong(100_000L)
        val scorer = SolApiCircuitScorer(nowMsProvider = { clock.get() })
        scorer.recordFailure("r_primary", isRateLimitOrTimeout = true) // +15s -> 115_000
        clock.addAndGet(5_000L)
        scorer.recordFailure("r_backup", isRateLimitOrTimeout = true) // +15s -> 120_000
        assertEquals(
            "When all routes are cooling, soonest-to-recover must go first",
            listOf("r_primary", "r_backup"),
            scorer.prioritize(listOf("r_backup", "r_primary")) { it },
        )
        assertTrue(scorer.isCoolingDown("r_primary"))
        scorer.resetCooldowns()
        assertFalse("Network handoff must clear stale cooldowns immediately", scorer.isCoolingDown("r_primary"))
        assertFalse(scorer.isCoolingDown("r_backup"))
    }

    @Test
    fun braveSearchTimeoutTriggersFastDomesticFallbackWithBingUrlUnwrapAndSnippets() = runBlocking {
        val targetUrl = "https://news.example.cn/2026/sol-next-v930"
        val encodedBingTarget = "a1" + Base64.getUrlEncoder().withoutPadding().encodeToString(targetUrl.toByteArray(Charsets.UTF_8))
        val bingHtml = """
            <html><body><ol id="b_results">
              <li class="b_algo">
                <h2><a href="https://cn.bing.com/ck/a?u=$encodedBingTarget&amp;ntb=1">Sol Next v9.3.0 正式发布亮点</a></h2>
                <div class="b_caption"><p>端侧神经网络语音、后台独立虚拟屏与高速联网搜索全面升级 &mdash; 实测更快。</p></div>
              </li>
            </ol></body></html>
        """.trimIndent()

        val srv = MockWebServer()
        srv.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = request.path.orEmpty()
                return when {
                    p.startsWith("/brave") -> MockResponse()
                        .setResponseCode(200)
                        .setHeadersDelay(3_000L, TimeUnit.MILLISECONDS)
                        .setBody("""{"web":{"results":[]}}""")
                    p.startsWith("/bing") -> MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "text/html; charset=utf-8")
                        .setBody(bingHtml)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        srv.start()
        try {
            val clock = AtomicLong(1_000_000L)
            val engine = SolDeepResearchEngine(
                mesh = SolMeshClient(routerBaseUrl = "", deepseekApiKey = ""),
                braveApiKeyProvider = { "BSA_FAKE_UNIT_KEY_001" },
                braveEndpointOverride = srv.url("/brave?q={query}&count={count}").toString(),
                domesticFallbackEndpointsOverride = listOf(srv.url("/bing?q={query}").toString()),
                braveTimeoutMs = 900L,
                domesticProbeDelayMs = 250L,
                nowMsProvider = { clock.get() },
            )
            val t0 = System.nanoTime()
            val hits = engine.quickWebSearch("Sol Next 最新发布", maxResults = 5)
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
            assertEquals(1, hits.size)
            assertEquals(targetUrl, hits[0].url)
            assertEquals("Sol Next v9.3.0 正式发布亮点", hits[0].title)
            assertTrue("Bing snippet must be extracted & entities decoded: ${hits[0].snippet}", hits[0].snippet.contains("后台独立虚拟屏") && hits[0].snippet.contains("—"))
            assertTrue("Staggered fallback should finish quickly (< 2.5s), took ${elapsedMs}ms", elapsedMs < 2_500L)

            val formatted = SolDeepResearchEngine.formatQuickSearchContext(hits)
            assertTrue(formatted.contains("[1] Sol Next v9.3.0 正式发布亮点 — $targetUrl"))
            assertTrue(formatted.contains("摘要："))

            // 2nd timeout trips adaptive Brave cooldown; resetBraveCooldown() clears it!
            engine.quickWebSearch("Sol Next 评测", maxResults = 3)
            assertTrue("Two consecutive Brave timeouts must engage adaptive cooldown", engine.isBraveCoolingDown())
            engine.resetBraveCooldown()
            assertFalse(engine.isBraveCoolingDown())
        } finally {
            srv.shutdown()
        }
    }

    @Test
    fun otaDownloaderSupportsResumableRangeSha256FailoverAndCorruptedFileCleanup() = runBlocking {
        val validPayload = ByteArray(48 * 1024) { idx -> ((idx * 37 + 11) and 0xFF).toByte() }
        val corruptPayload = ByteArray(48 * 1024) { idx -> ((idx * 19 + 3) and 0xFF).toByte() }
        val validSha = sha256Hex(validPayload)
        val rangeHeadersSeen = mutableListOf<String>()

        val srv = MockWebServer()
        srv.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = request.getHeader("Range")
                if (range != null) rangeHeadersSeen += range
                val data = if (request.path == "/corrupt.apk") corruptPayload else validPayload
                if (range != null && range.startsWith("bytes=")) {
                    val parts = range.removePrefix("bytes=").split("-")
                    val start = parts[0].toInt()
                    val end = parts.getOrNull(1)?.takeIf { it.isNotEmpty() }?.toIntOrNull() ?: (data.size - 1)
                    if (start >= data.size) {
                        return MockResponse().setResponseCode(416)
                    }
                    val safeEnd = end.coerceAtMost(data.size - 1)
                    val slice = data.copyOfRange(start, safeEnd + 1)
                    return MockResponse()
                        .setResponseCode(206)
                        .setHeader("Accept-Ranges", "bytes")
                        .setHeader("Content-Type", "application/vnd.android.package-archive")
                        .setHeader("Content-Range", "bytes $start-$safeEnd/${data.size}")
                        .setBody(Buffer().write(slice))
                }
                return MockResponse()
                    .setResponseCode(200)
                    .setHeader("Accept-Ranges", "bytes")
                    .setHeader("Content-Type", "application/vnd.android.package-archive")
                    .setBody(Buffer().write(data))
            }
        }
        srv.start()
        val tmpDir = File(System.getProperty("java.io.tmpdir"), "sol_ota_resilience_${System.nanoTime()}").apply { mkdirs() }
        try {
            val client = OkHttpClient.Builder().connectTimeout(3, TimeUnit.SECONDS).readTimeout(5, TimeUnit.SECONDS).build()

            // 1. True Range Resume from an existing valid half-downloaded .part file
            val resumeFile = File(tmpDir, "resume.apk.part")
            val half = validPayload.size / 2
            resumeFile.writeBytes(validPayload.copyOfRange(0, half))
            val resumeRes = SolOtaDownloader.downloadAccelerated(
                mirrors = listOf(srv.url("/valid.apk").toString()),
                partFile = resumeFile,
                client = client,
                minBytes = 1024L,
                maxStreams = 4,
                parallelThresholdBytes = 256L * 1024L,
                allowLocalhostForTest = true,
                expectedSha256 = validSha,
                resumeExisting = true,
            )
            assertTrue("Resume failed: ${resumeRes.error}", resumeRes.ok)
            assertTrue("Expected Range resume header starting at $half, saw: $rangeHeadersSeen", rangeHeadersSeen.any { it == "bytes=$half-" })
            assertArrayEquals(validPayload, resumeFile.readBytes())

            // 2. Mirror #1 serves corrupted bytes (wrong SHA-256) -> wipes corrupted file & fails over to Mirror #2!
            val failoverFile = File(tmpDir, "failover.apk.part")
            val failoverRes = SolOtaDownloader.downloadAccelerated(
                mirrors = listOf(srv.url("/corrupt.apk").toString(), srv.url("/valid.apk").toString()),
                partFile = failoverFile,
                client = client,
                minBytes = 1024L,
                maxStreams = 1,
                allowLocalhostForTest = true,
                expectedSha256 = validSha,
            )
            assertTrue("Failover after corrupt mirror failed: ${failoverRes.error}", failoverRes.ok)
            assertArrayEquals(validPayload, failoverFile.readBytes())

            // 3. All mirrors corrupted -> fails cleanly AND deletes corrupted .part file!
            val allCorruptFile = File(tmpDir, "all_corrupt.apk.part")
            val failRes = SolOtaDownloader.downloadAccelerated(
                mirrors = listOf(srv.url("/corrupt.apk").toString()),
                partFile = allCorruptFile,
                client = client,
                minBytes = 1024L,
                maxStreams = 1,
                allowLocalhostForTest = true,
                expectedSha256 = validSha,
            )
            assertFalse("Corrupted mirror must be rejected by SHA-256", failRes.ok)
            assertFalse("Corrupted partial file MUST be deleted on failure", allCorruptFile.exists())
        } finally {
            srv.shutdown()
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun releaseUpdaterDoesNotDoubleWrapDirectVpsMirrorUrls() {
        val vpsDirect = "https://webui.67-230-181-51.sslip.io/assets/sol-public/v9.3.0/Sol-Next-v9.3.0-public-arm64.apk"
        val mirrors = SolReleaseUpdater.buildDownloadMirrors(
            rawUrl = vpsDirect,
            vpsMirrorPrefix = SolReleaseUpdater.DEFAULT_VPS_MIRROR_PREFIX,
        )
        assertEquals(listOf(vpsDirect), mirrors)
        assertFalse("Must never double-wrap VPS URL", mirrors.any { it.contains("sol-updates/https://webui") })

        val ghUrl = "https://github.com/chongyangzhang92-hub/Sol-Next/releases/download/v9.3.0/Sol-Next-v9.3.0-public-arm64.apk"
        val ghMirrors = SolReleaseUpdater.buildDownloadMirrors(
            rawUrl = ghUrl,
            vpsMirrorPrefix = SolReleaseUpdater.DEFAULT_VPS_MIRROR_PREFIX,
        )
        assertEquals(SolReleaseUpdater.DEFAULT_VPS_MIRROR_PREFIX + ghUrl, ghMirrors.first())
        assertTrue(ghMirrors.contains(ghUrl))
    }
}
