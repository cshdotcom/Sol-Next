package ai.sol.next.skydive

import ai.sol.next.os.SolA11yImeInjector
import ai.sol.next.os.SolInkMarks
import ai.sol.next.os.SolRestrictedSettingsGuide
import ai.sol.next.os.SolVoiceBars
import ai.sol.next.os.SolVoiceSpectrum
import android.text.InputType
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.util.Base64
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin

class SolJoyrideIntegrationTest {

    @Test
    fun imeInjectorBlocksSensitivePasswordTypesAndResolvesActions() {
        assertTrue(SolA11yImeInjector.isSensitiveInputType(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD))
        assertTrue(SolA11yImeInjector.isSensitiveInputType(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD))
        assertTrue(SolA11yImeInjector.isSensitiveInputType(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD))
        assertTrue(SolA11yImeInjector.isSensitiveInputType(InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD))
        assertFalse(SolA11yImeInjector.isSensitiveInputType(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_NORMAL))

        val binding = SolA11yImeInjector.Binding(windowId = 42, packageName = "com.example.chat")
        assertTrue(binding.matches(42, "com.example.chat", InputType.TYPE_CLASS_TEXT))
        assertFalse(binding.matches(42, "com.example.chat", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD))
        assertFalse(binding.matches(43, "com.example.chat", InputType.TYPE_CLASS_TEXT))
        assertFalse(binding.matches(42, "com.other.app", InputType.TYPE_CLASS_TEXT))

        // Tab must never trigger Send/Go/Done; only Next.
        assertNull(SolA11yImeInjector.resolveNavigationAction("tab", EditorInfo.IME_ACTION_SEND))
        assertEquals(EditorInfo.IME_ACTION_NEXT, SolA11yImeInjector.resolveNavigationAction("tab", EditorInfo.IME_ACTION_NEXT))
        assertEquals(EditorInfo.IME_ACTION_NEXT, SolA11yImeInjector.resolveNavigationAction("tab", EditorInfo.IME_FLAG_NAVIGATE_NEXT))

        assertEquals(EditorInfo.IME_ACTION_SEARCH, SolA11yImeInjector.resolveExplicitImeAction("search", 0))
        assertEquals(EditorInfo.IME_ACTION_SEND, SolA11yImeInjector.resolveExplicitImeAction("enter", EditorInfo.IME_ACTION_SEND))
        assertEquals(KeyEvent.KEYCODE_DEL, SolA11yImeInjector.resolveKeyCode("backspace"))
        assertEquals(KeyEvent.KEYCODE_ENTER, SolA11yImeInjector.resolveKeyCode("return"))
    }

    @Test
    fun chatCredentialsExtractsWorkspaceAndIsolatesFreshSignIn() {
        fun fakeJwt(accountId: String): String {
            val header = Base64.getUrlEncoder().withoutPadding().encodeToString("""{"alg":"RS256"}""".toByteArray())
            val payload = Base64.getUrlEncoder().withoutPadding().encodeToString(
                """{"https://api.openai.com/auth":{"chatgpt_account_id":"$accountId"}}""".toByteArray(),
            )
            return "$header.$payload.sig"
        }

        val tokenA = fakeJwt("acct_workspace_A")
        val fresh = SolChatCredentials.exchanged(JSONObject().put("access_token", tokenA))
        assertEquals("acct_workspace_A", fresh.accountId)

        // Refresh without account claim preserves previous workspace.
        val refreshed = SolChatCredentials.exchanged(JSONObject().put("access_token", "opaque.token"), fresh)
        assertEquals("acct_workspace_A", refreshed.accountId)

        // Fresh login without account claim MUST NOT inherit old workspace.
        val cleanLogin = SolChatCredentials.exchanged(JSONObject().put("access_token", "opaque.token"), null)
        assertNull(cleanLogin.accountId)
    }

    @Test
    fun pkceChallengeAndCallbackParsingEnforceStateAndS256() {
        // RFC 7636 Appendix B test vector
        val verifier = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"
        assertEquals("E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM", SolOpenAiPkceLogin.generateCodeChallenge(verifier))

        val url = SolOpenAiPkceLogin.buildAuthorizeUrl(
            state = "state123",
            codeChallenge = "chal456",
            switching = true,
            currentWorkspaceId = "ws_99",
        )
        assertTrue(url.startsWith("https://auth.openai.com/oauth/authorize?"))
        assertTrue("code_challenge_method=S256" in url)
        assertTrue("codex_cli_simplified_flow=true" in url)
        assertTrue("prompt=select_account" in url)
        assertTrue("current_workspace_id=ws_99" in url)

        val ok = SolOpenAiPkceLogin.parseCallbackRequestLine("GET /auth/callback?code=abc_99&state=state123 HTTP/1.1", "state123")
        assertEquals(SolOpenAiPkceLogin.CallbackParseResult.Success("abc_99"), ok)

        val wrongState = SolOpenAiPkceLogin.parseCallbackRequestLine("GET /auth/callback?code=abc&state=bad HTTP/1.1", "state123")
        assertEquals(SolOpenAiPkceLogin.CallbackParseResult.Ignore, wrongState)

        val denied = SolOpenAiPkceLogin.parseCallbackRequestLine("GET /auth/callback?error=access_denied&state=state123 HTTP/1.1", "state123")
        assertEquals(SolOpenAiPkceLogin.CallbackParseResult.Denied, denied)
    }

    @Test
    fun inkMarksSupersedesAndPrunesCaptionsCleanly() {
        val marks = SolInkMarks<String>(supersededMs = 2500L, maxCaptions = 2, maxMarks = 10)
        marks.addCaption("first", SolInkMarks.Box(0, 0, 100, 40), now = 1000L)
        marks.addCaption("second", SolInkMarks.Box(0, 80, 100, 120), now = 2000L)
        assertEquals(listOf("first", "second"), marks.items())
        assertEquals(4500L, marks.nextExpiry())

        assertFalse(marks.prune(4499L))
        assertTrue(marks.prune(4500L))
        assertEquals(listOf("second"), marks.items())

        // Overlapping box replaces existing caption immediately.
        marks.addCaption("updated", SolInkMarks.Box(10, 90, 90, 110), now = 5000L)
        assertEquals(listOf("updated"), marks.items())
    }

    @Test
    fun voiceSpectrumGatesSilenceAndDetectsSpeechToneWithSpringBars() {
        val rate = 16_000
        val spectrum = SolVoiceSpectrum(rate)
        val silentPcm = ByteArray(rate / 25 * 2)
        val silentBands = spectrum.add(silentPcm)
        assertNotNull(silentBands)
        assertTrue(silentBands!!.all { it == 0.0 })

        // Generate 40ms of 1 kHz speech-band sine wave.
        val sampleCount = rate / 25
        val tone = ByteArray(sampleCount * 2)
        for (i in 0 until sampleCount) {
            val s = (sin(2.0 * PI * 1000.0 * i / rate) * 18_000.0).roundToInt().toShort()
            tone[i * 2] = (s.toInt() and 0xFF).toByte()
            tone[i * 2 + 1] = ((s.toInt() shr 8) and 0xFF).toByte()
        }
        val bands = spectrum.add(tone)
        assertNotNull(bands)
        assertTrue("Expected speech energy in mid-bands", bands!!.max() > 0.35)

        val bars = SolVoiceBars()
        assertTrue(bars.level(bands, 100L))
        assertTrue(bars.advance(160L))
        assertTrue(bars.heights.max() > 0.1f)
    }

    @Test
    fun skydiveFramesInjectsStimeV3SeiAndMaintainsEven540pGeometry() {
        assertEquals(540 to 1200, SolSkydiveVideo.captureSize(1080, 2400))
        assertEquals(1200 to 540, SolSkydiveVideo.captureSize(2400, 1080))

        // Minimal Annex-B SPS + IDR slice
        val annexB = byteArrayOf(
            0, 0, 0, 1, 0x67, 0x42, 0x00, 0x1E,
            0, 0, 0, 1, 0x65, 0x88.toByte(), 0x84.toByte(), 0x21,
        )
        val timed = SolSkydiveFrames.timedSample(ByteBuffer.wrap(annexB), 3_999_000_123L, 42_000L)
        val out = ByteArray(timed.remaining()).also { timed.get(it) }
        assertTrue("Expected SEI NAL (type 6) injected before IDR slice", out.size > annexB.size + 40)
        // Verify NAL type 6 follows SPS (index 8..12: 00 00 00 01 06)
        assertEquals(0.toByte(), out[8])
        assertEquals(0.toByte(), out[9])
        assertEquals(0.toByte(), out[10])
        assertEquals(1.toByte(), out[11])
        assertEquals(6.toByte(), out[12])

        var fakeNs = 1_000_000L
        val clock = SolPictureClock(now = { fakeNs }, waitNanos = { fakeNs += it }, origin = 1_000_000L)
        val (ms1, _) = clock.next()
        val (ms2, _) = clock.next()
        assertTrue("PictureClock must emit strictly increasing NTP milliseconds", ms2 > ms1)
    }

    @Test
    fun skydiveSignalingBuildsValidOfferAndCategorizesErrorsWithoutEcho() {
        val offer = SolSkydiveSignaling.buildOffer("v=0\r\no=- 1 1 IN IP4 127.0.0.1\r\n", SolSkydiveSignaling.Platform.MACOS_EVALUATION, true)
        assertEquals("skydive", offer.getJSONObject("session").getString("type"))
        assertEquals("webrtc", offer.getJSONObject("transport").getString("type"))
        assertEquals(0, offer.getJSONObject("transport").getInt("dcid"))

        val parsed = SolSkydiveSignaling.parseAnswer(
            JSONObject()
                .put("session", JSONObject().put("id", "sess_001"))
                .put("transport", JSONObject().put("type", "webrtc").put("dcid", 0).put("sdp", "v=0\r\n")),
        )
        assertEquals("sess_001", parsed.id)

        val ent = SolSkydiveSignaling.Status(400, ByteArrayInputStream("""{"error":{"message":"Skydive access required"}}""".toByteArray()))
        assertEquals("entitlement", ent.category)
        assertTrue(ent.accessDenied())

        val lim = SolSkydiveSignaling.Status(429, ByteArrayInputStream("""{"error":{"code":"usage_limit_reached"}}""".toByteArray()))
        assertEquals("usage_limit", lim.category)
        assertTrue(lim.usageLimited())
    }

    @Test
    fun sessionMicrophoneAndCursorIdleAndOemGuideBehaveDeterministically() {
        var recording = false
        val statuses = mutableListOf<String>()
        val mic = SolSessionMicrophone(
            record = { enabled, applied -> recording = enabled; applied() },
            status = { statuses += it },
        )
        mic.mute(true)
        mic.connect()
        assertFalse("Muted mic before connect must remain muted after connect", recording)
        mic.mute(false)
        assertTrue(recording)

        val idle = SolCursorIdle()
        val baseAngle = idle.angle(1200L)
        idle.move(1200L, 200L)
        assertTrue(kotlin.math.abs(idle.angle(1350L)) <= kotlin.math.abs(baseAngle) + 0.01f)

        assertEquals(SolRestrictedSettingsGuide.Profile.SAMSUNG_15, SolRestrictedSettingsGuide.detectProfile("samsung", "samsung", 35))
        assertEquals(SolRestrictedSettingsGuide.Profile.XIAOMI_HYPEROS, SolRestrictedSettingsGuide.detectProfile("Xiaomi", "Redmi", 35))
        assertEquals(SolRestrictedSettingsGuide.Profile.LEGACY_PRE_13, SolRestrictedSettingsGuide.detectProfile("Google", "google", 31))
        assertTrue(SolRestrictedSettingsGuide.copyFor(SolRestrictedSettingsGuide.Profile.SAMSUNG_15, english = false).needsRestrictedSettingsUnlock)
        assertFalse(SolRestrictedSettingsGuide.copyFor(SolRestrictedSettingsGuide.Profile.LEGACY_PRE_13, english = true).needsRestrictedSettingsUnlock)
    }

    @Test
    fun pureKotlinSkydiveProtocolEngineHandlesHandshakeCommandsInkAndSafety() = kotlinx.coroutines.runBlocking {
        val sent = mutableListOf<JSONObject>()
        val dispatched = mutableListOf<Pair<String, JSONObject>>()
        var activated = false
        var outcome: SolSkydiveCalls.Outcome? = null

        val engine = SolSkydiveProtocolEngine(
            send = { raw -> sent += JSONObject(raw) },
            activate = { activated = true },
            end = { outcome = it },
            dispatch = { method, params, done ->
                dispatched += method to params
                done(true)
            },
            scheduleDelay = { _, _ -> ({}) },
        )

        engine.start(id = "sess_1", task = "Check battery", ink = true)
        engine.onDataChannelMessage(
            JSONObject()
                .put("type", "session.created")
                .put("session", JSONObject().put("id", "sess_1"))
                .toString(),
        )
        assertFalse("Task mode must wait for input.accepted before activating capture", activated)
        assertEquals(1, sent.size)
        val append = sent.first()
        assertEquals("input.text.append", append.getString("type"))
        assertEquals("Check battery", append.getString("text"))

        engine.onDataChannelMessage(
            JSONObject()
                .put("type", "input.accepted")
                .put("delivery", "inference_transport")
                .put("client_event_id", append.getString("event_id"))
                .toString(),
        )
        assertTrue("Task mode activates after input.accepted", activated)

        engine.onFrame(inputWindow = 1L, frameId = 100L, stamp = 100L, width = 540, height = 1200)
        // Dispatch move + click + ink + label in one ordered batch.
        val updates = org.json.JSONArray()
            .put(
                JSONObject()
                    .put("op", "ready")
                    .put("command_id", "c1")
                    .put("input_video_capture_ntp_ms", 100L)
                    .put(
                        "command",
                        JSONObject()
                            .put("type", "computer.move")
                            .put("x", JSONObject().put("absolute", 200))
                            .put("y", JSONObject().put("absolute", 400)),
                    ),
            )
            .put(
                JSONObject()
                    .put("op", "ready")
                    .put("command_id", "c2")
                    .put("input_video_capture_ntp_ms", 100L)
                    .put("command", JSONObject().put("type", "computer.click").put("button", "left")),
            )
            .put(
                JSONObject()
                    .put("op", "ready")
                    .put("command_id", "c3")
                    .put("input_video_capture_ntp_ms", 100L)
                    .put(
                        "command",
                        JSONObject()
                            .put("type", "computer.ink")
                            .put("tool", "pen2")
                            .put("points", org.json.JSONArray().put("10,20").put("30,40"))
                            .put("color", "#00AAFF"),
                    ),
            )
            .put(
                JSONObject()
                    .put("op", "ready")
                    .put("command_id", "c4")
                    .put("command", JSONObject().put("type", "computer.label").put("text", "Opening Settings")),
            )

        engine.onDataChannelMessage(
            JSONObject()
                .put("type", "computer.commands")
                .put("batch_seq", 0L)
                .put("updates", updates)
                .toString(),
        )

        assertEquals(listOf("skydive_cursor", "click", "skydive_ink", "skydive_label"), dispatched.map { it.first })
        assertEquals("Opening Settings", dispatched[3].second.getString("text"))

        // Tool calls must be explicitly rejected.
        engine.onDataChannelMessage(
            JSONObject().put("type", "tool.call").put("call_id", "tool_42").toString(),
        )
        assertTrue(sent.any { it.optString("type") == "tool.result.submit" && it.optString("call_id") == "tool_42" && it.optString("status") == "failed" })

        // Safety start interrupts in-flight commands; safety finish resumes cleanly.
        engine.onDataChannelMessage(JSONObject().put("type", "computer.safety.started").put("check_id", "chk_1").toString())
        engine.onDataChannelMessage(
            JSONObject().put("type", "computer.safety.finished").put("check_id", "chk_1").put("outcome", "allowed").toString(),
        )

        // Hangup closes gracefully with FINISHED.
        engine.onDataChannelMessage(
            JSONObject()
                .put("type", "computer.commands")
                .put("batch_seq", 1L)
                .put(
                    "updates",
                    org.json.JSONArray().put(
                        JSONObject()
                            .put("op", "ready")
                            .put("command_id", "c_stop")
                            .put("command", JSONObject().put("type", "computer.hangup")),
                    ),
                )
                .toString(),
        )
        assertEquals(SolSkydiveCalls.Outcome.FINISHED, outcome)
    }

    @Test
    fun universalNonChatGptVoiceVirtualScreenRoutingAndLocalOcrReadoutWork() {
        // Non-ChatGPT user with offline SenseVoice installed (no Realtime, no Cloud ASR, even no GMS!)
        assertEquals(
            ai.sol.next.canvas.MobileVoiceBackend.LOCAL_SENSEVOICE,
            ai.sol.next.canvas.MobileLiveTalk.selectBackend(
                hasRealtime = false,
                hasCloudAsr = false,
                hasSenseVoice = true,
                hasSystemSpeech = false,
                phoneApproved = true,
            ),
        )
        // Non-ChatGPT user with Android system speech (no SenseVoice, no ChatGPT)
        assertEquals(
            ai.sol.next.canvas.MobileVoiceBackend.SYSTEM_SPEECH,
            ai.sol.next.canvas.MobileLiveTalk.selectBackend(
                hasRealtime = false,
                hasCloudAsr = false,
                hasSenseVoice = false,
                hasSystemSpeech = true,
                phoneApproved = true,
            ),
        )
        // Explicit user cloud ASR still takes priority over phone voice
        assertEquals(
            ai.sol.next.canvas.MobileVoiceBackend.CLOUD_ASR,
            ai.sol.next.canvas.MobileLiveTalk.selectBackend(
                hasRealtime = false,
                hasCloudAsr = true,
                hasSenseVoice = true,
                hasSystemSpeech = true,
                phoneApproved = false,
            ),
        )
        // No phone approval and no configured voice model -> null (must not secretly record)
        assertNull(
            ai.sol.next.canvas.MobileLiveTalk.selectBackend(
                hasRealtime = false,
                hasCloudAsr = false,
                hasSenseVoice = true,
                hasSystemSpeech = true,
                phoneApproved = false,
            ),
        )

        // Little-endian PCM16 decoding accuracy (for SenseVoice input)
        val pcm = byteArrayOf(0x00, 0x00, 0x34, 0x12, 0xFF.toByte(), 0xFF.toByte())
        val shorts = ai.sol.next.canvas.MobileLiveTalk.pcm16LeToShortArray(pcm)
        assertEquals(3, shorts.size)
        assertEquals(0.toShort(), shorts[0])
        assertEquals(0x1234.toShort(), shorts[1])
        assertEquals((-1).toShort(), shorts[2])

        // RMS dB -> 5-band spectrum levels safety
        assertTrue(SolVoiceSpectrum.bandsFromRmsDb(-2f).all { it == 0.0 })
        assertTrue(SolVoiceSpectrum.bandsFromRmsDb(Float.NaN).all { it == 0.0 })
        val speechBands = SolVoiceSpectrum.bandsFromRmsDb(8f)
        assertEquals(5, speechBands.size)
        assertTrue(speechBands[2] > 0.7)

        // Local OCR screen summary for non-ChatGPT "看看屏幕"
        val ocrSummary = ai.sol.next.canvas.MobileTaskVoice.buildLocalScreenSummary(
            screenIndex = 1,
            statusLabel = "运行中",
            lastStep = "正在查看设置页",
            ocrText = "设置\n电池 85%\n设置\nWLAN 已连接",
            taskActive = true,
        )
        assertTrue(ocrSummary.contains("第1屏"))
        assertTrue(ocrSummary.contains("正在查看设置页"))
        assertTrue(ocrSummary.contains("电池 85%"))

        val standbySummary = ai.sol.next.canvas.MobileTaskVoice.buildLocalScreenSummary(
            screenIndex = 2,
            statusLabel = "待命",
            lastStep = "",
            ocrText = "",
            taskActive = false,
        )
        assertTrue(standbySummary.contains("第2屏"))
        assertTrue(standbySummary.contains("说出你想执行的任务"))
    }

    @Test
    fun controlsWaitSpatialScreenMapAndUniversalDeepSeekSkydiveEngineWorkEndToEnd() {
        // 1. ControlsWait 5s reconnect state machine (1-to-1 Joyride parity)
        val wait = SolControlsWait()
        assertEquals(SolControlsWait.Result.IDLE, wait.advance(1000L, connected = false, enabled = true))
        wait.begin(1000L)
        assertEquals(SolControlsWait.Result.WAIT, wait.advance(2500L, connected = false, enabled = true))
        assertEquals(SolControlsWait.Result.READY, wait.advance(3000L, connected = true, enabled = true))
        assertEquals(SolControlsWait.Result.IDLE, wait.advance(3100L, connected = true, enabled = true))

        wait.begin(10_000L)
        assertEquals(SolControlsWait.Result.TIMEOUT, wait.advance(15_000L, connected = false, enabled = true))
        wait.begin(20_000L)
        assertEquals(SolControlsWait.Result.ENABLE, wait.advance(20_500L, connected = false, enabled = false))

        // 2. SpatialScreenMap fuses OCR boxes with Accessibility tree cleanly without duplicates
        val tree = listOf(
            SolSpatialScreenMap.SpatialElement(
                id = "1",
                text = "搜索",
                role = "edit",
                cx = 500,
                cy = 80,
                left = 80,
                top = 50,
                right = 920,
                bottom = 110,
                clickable = true,
                editable = true,
                scrollable = false,
                checked = null,
                focused = false,
                source = SolSpatialScreenMap.Source.UI_TREE,
            ),
        )
        val ocr = listOf(
            // Duplicate of "搜索" at same coordinate -> must be deduplicated
            ai.sol.next.vision.OcrBox(
                text = "搜索",
                xNorm = 500,
                yNorm = 80,
                leftNorm = 90,
                topNorm = 52,
                rightNorm = 910,
                bottomNorm = 108,
            ),
            // New visual-only WebView/Game button -> must be fused as [O1]
            ai.sol.next.vision.OcrBox(
                text = "立即开始",
                xNorm = 500,
                yNorm = 890,
                leftNorm = 360,
                topNorm = 860,
                rightNorm = 640,
                bottomNorm = 920,
            ),
        )
        val fused = SolSpatialScreenMap.fuseOcrBoxes(tree, ocr)
        assertEquals(2, fused.size)
        assertEquals("O1", fused[1].id)
        assertEquals("立即开始", fused[1].text)

        val snap = SolSpatialScreenMap.buildSnapshot(
            packageName = "com.example.game",
            screenWidth = 1080,
            screenHeight = 2400,
            elements = fused,
            hasWebView = true,
            keyboardVisible = false,
        )
        assertTrue(snap.sparse)
        assertTrue("[TOP_BAR]" in snap.promptText)
        assertTrue("[BOTTOM_BAR]" in snap.promptText)
        assertTrue("[O1] \"立即开始\" @(500,890)" in snap.promptText)

        // 3. Universal Skydive Engine parses DeepSeek <think> + fenced JSON + generates Screen Ink payloads
        val deepSeekRaw = """
            <think>用户想点击屏幕底部的立即开始按钮，先用红圈圈出来再点击。</think>
            ```json
            {
              "say": "找到立即开始按钮了，我这就帮你点一下",
              "label": "正在点击立即开始",
              "ink": {"kind": "circle", "x": 500, "y": 890, "r": 55, "color": "red", "text": "立即开始"},
              "action": {"type": "click", "x": 500, "y": 890}
            }
            ```
        """.trimIndent()
        val parsed = SolUniversalSkydiveEngine.parseDecision(deepSeekRaw)
        assertNotNull(parsed)
        assertEquals("click", parsed!!.action.type)
        assertEquals(500, parsed.action.x)
        assertEquals(890, parsed.action.y)
        assertEquals("正在点击立即开始", parsed.label)
        assertEquals("circle", parsed.ink?.kind)

        val inkPayloads = SolUniversalSkydiveEngine.toOverlayInkPayloads(parsed.ink!!, 540, 1200)
        assertEquals(2, inkPayloads.size) // 25-point circle stroke + floating caption bubble
        assertEquals(50, inkPayloads[0].getJSONArray("xy").length())
        assertEquals("立即开始", inkPayloads[1].getString("text"))

        // Malformed or unknown action must be rejected safely
        assertNull(SolUniversalSkydiveEngine.parseDecision("""{"action":{"type":"shell_exec"}}"""))
    }
}
