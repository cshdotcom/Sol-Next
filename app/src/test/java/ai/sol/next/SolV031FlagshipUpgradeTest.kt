/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next

import ai.sol.next.auto.SolCarAutoConnectEngine
import ai.sol.next.bridge.SolExternalApiBridge
import ai.sol.next.os.SolGkdAdSkipEngine
import ai.sol.next.os.SolSocProfileEngine
import ai.sol.next.superapp.SolInteractiveBrowserController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class SolV031FlagshipUpgradeTest {

    @Test
    fun gkdJson5SubscriptionNormalizerAndParserHandleRealWorldSubscriptions() {
        val rawJson5 = """
            // AIsouler / lisonge style GKD JSON5 subscription
            {
              id: 517,
              name: '全局测试订阅',
              /* block comment with 'quotes' and "double" */
              apps: [
                {
                  id: 'com.ss.android.ugc.aweme',
                  name: '抖音',
                  groups: [
                    {
                      key: 0,
                      name: '开屏广告',
                      rules: [
                        {
                          matches: '[text*="跳过"][text.length<=6]',
                        },
                      ],
                    },
                  ],
                },
                {
                  id: 'com.tencent.mm',
                  name: '微信',
                  groups: [
                    {
                      key: 1,
                      name: '广告弹窗',
                      rules: '[desc="关闭广告"]',
                    },
                  ],
                },
              ],
            }
        """.trimIndent()

        val strict = SolGkdAdSkipEngine.normalizeJson5ToStrictJson(rawJson5)
        assertTrue("Normalized JSON must quote keys", strict.contains("\"apps\":"))
        assertTrue("Normalized JSON must convert single quotes", strict.contains("\"com.ss.android.ugc.aweme\""))

        val (subName, rules) = SolGkdAdSkipEngine.parseGkdSubscriptionJson(rawJson5)
        assertEquals("全局测试订阅", subName)
        assertEquals(2, rules.size)
        assertTrue(rules.any { it.appId == "com.tencent.mm" && it.selector == "[desc=\"关闭广告\"]" })
        assertTrue(rules.any { it.appId == "com.ss.android.ugc.aweme" && it.selector.contains("跳过") })

        // Single-app JSON5 subscription format must also parse cleanly
        val singleAppJson5 = """
            {
              id: 'com.eg.android.AlipayGphone',
              name: '支付宝',
              groups: [{ key: 0, name: '弹窗关闭', rules: '[vid="close_btn"]' }],
            }
        """.trimIndent()
        val (_, singleRules) = SolGkdAdSkipEngine.parseGkdSubscriptionJson(singleAppJson5)
        assertEquals(1, singleRules.size)
        assertEquals("com.eg.android.AlipayGphone", singleRules.single().appId)
    }

    @Test
    fun flagshipSocClassifierCoversSnapdragonDimensityAndExynos() {
        val sd8Elite = SolSocProfileEngine.classify(
            socManufacturer = "QTI",
            socModel = "SM8750",
            hardware = "qcom",
            board = "sun",
            cpuCores = 8,
        )
        assertEquals(SolSocProfileEngine.Vendor.QUALCOMM_SNAPDRAGON, sd8Elite.vendor)
        assertEquals(SolSocProfileEngine.Tier.ULTRA_FLAGSHIP, sd8Elite.tier)
        assertTrue(sd8Elite.preferXnnpack)
        assertTrue(sd8Elite.isAllBigCore)

        val dimensity9500 = SolSocProfileEngine.classify(
            socManufacturer = "MediaTek",
            socModel = "MT6993",
            hardware = "mt6993",
            board = "k6993",
            cpuCores = 8,
        )
        assertEquals(SolSocProfileEngine.Vendor.MEDIATEK_DIMENSITY, dimensity9500.vendor)
        assertEquals(SolSocProfileEngine.Tier.ULTRA_FLAGSHIP, dimensity9500.tier)
        assertTrue("Dimensity All-Big-Core should boost ADPF thread count", dimensity9500.turboThreads >= 6)

        val exynos2500 = SolSocProfileEngine.classify(
            socManufacturer = "Samsung",
            socModel = "S5E9955",
            hardware = "s5e9955",
            board = "erd9955",
            cpuCores = 10,
        )
        assertEquals(SolSocProfileEngine.Vendor.SAMSUNG_EXYNOS, exynos2500.vendor)
        assertEquals(SolSocProfileEngine.Tier.ULTRA_FLAGSHIP, exynos2500.tier)
        assertTrue(exynos2500.isDecaCore)
        assertTrue("Exynos Deca-Core should preserve thermal headroom margin", exynos2500.fallbackModerateThermal <= 0.78f)
    }

    @Test
    fun builtInBrowserDesktopMobileUaAndAlternatingTakeoverStateMachineWork() {
        assertEquals(
            "https://www.bilibili.com/video/BV123",
            SolInteractiveBrowserController.normalizeUrlForUa(
                "https://m.bilibili.com/video/BV123",
                SolInteractiveBrowserController.UaMode.DESKTOP,
            ),
        )
        val deskUa = SolInteractiveBrowserController.userAgentFor(SolInteractiveBrowserController.UaMode.DESKTOP)
        assertTrue(deskUa.contains("Macintosh") || deskUa.contains("Windows NT"))
        assertFalse(deskUa.contains("Mobile"))
        assertTrue(
            SolInteractiveBrowserController.userAgentFor(SolInteractiveBrowserController.UaMode.MOBILE)
                .contains("Mobile"),
        )

        val ctrl = SolInteractiveBrowserController()
        val gen = ctrl.beginAgentRunGeneration()
        ctrl.setAgentHud(true, "AI 运行中", "Step 1")
        assertTrue(ctrl.isAgentRunCurrent(gen))

        // Pause for human takeover WITHOUT cancelling the run generation!
        ctrl.pauseForHumanTakeover("需要人工滑块验证")
        assertTrue(ctrl.state.value.humanTakeover)
        assertTrue("Human takeover must NOT cancel active AI run generation!", ctrl.isAgentRunCurrent(gen))

        // Hand back to AI with user steering note
        ctrl.handBackToAgent("已登录成功，继续下载报表")
        assertFalse(ctrl.state.value.humanTakeover)
        val delta = ctrl.consumeHandoffDelta()
        assertNotNull(delta)
        assertTrue(delta!!.contains("已登录成功，继续下载报表"))
        assertNull("Handoff delta must be consumed once", ctrl.consumeHandoffDelta())
    }

    @Test
    fun externalApiRequestParserAuthAndSnippetsWorkForPhoneAndPc() {
        val jsonReq = SolExternalApiBridge.parseRunRequest(
            method = "POST",
            queryParams = emptyMap(),
            contentType = "application/json; charset=utf-8",
            rawBody = """{"q":"帮我查明天天气","sync":true,"speak":true,"timeout_sec":45}""",
        )
        assertEquals("帮我查明天天气", jsonReq.query)
        assertTrue(jsonReq.sync)
        assertTrue(jsonReq.speak)
        assertEquals(45, jsonReq.timeoutSec)

        val plainReq = SolExternalApiBridge.parseRunRequest(
            method = "POST",
            queryParams = mapOf("sync" to "1"),
            contentType = "text/plain",
            rawBody = "打开微信发消息给张三",
        )
        assertEquals("打开微信发消息给张三", plainReq.query)
        assertTrue(plainReq.sync)

        assertTrue(SolExternalApiBridge.isLoopbackAddress("127.0.0.1"))
        assertTrue(SolExternalApiBridge.isLoopbackAddress("::1"))
        assertFalse(SolExternalApiBridge.isLoopbackAddress("192.168.1.50"))

        // Localhost no-auth succeeds without token; LAN strictly requires matching token!
        assertTrue(SolExternalApiBridge.isAuthorized(isLoopback = true, allowLocalNoAuth = true, expectedToken = "sol-abcd1234", providedToken = ""))
        assertFalse(SolExternalApiBridge.isAuthorized(isLoopback = false, allowLocalNoAuth = true, expectedToken = "sol-abcd1234", providedToken = ""))
        assertFalse(SolExternalApiBridge.isAuthorized(isLoopback = false, allowLocalNoAuth = true, expectedToken = "sol-abcd1234", providedToken = "wrong"))
        assertTrue(SolExternalApiBridge.isAuthorized(isLoopback = false, allowLocalNoAuth = true, expectedToken = "sol-abcd1234", providedToken = "sol-abcd1234"))

        val goSnippet = SolExternalApiBridge.buildSnippet("go_gsh", "http://127.0.0.1:18790", "http://192.168.1.8:18790", "sol-test1234")
        assertTrue(goSnippet.contains("CallSol") && goSnippet.contains("sol-test1234"))
    }

    @Test
    fun carLifeAutoDetectSelectionAndCarVoiceAssistantRoutingWork() {
        assertTrue(SolCarAutoConnectEngine.isLikelyCarBluetoothName("BYD DiLink 5.0"))
        assertTrue(SolCarAutoConnectEngine.isLikelyCarBluetoothName("Baidu CarLife Box"))
        assertTrue(SolCarAutoConnectEngine.isLikelyCarBluetoothName("VW MIB 8821"))
        assertTrue(SolCarAutoConnectEngine.isLikelyCarBluetoothName("理想 L7 车载蓝牙"))
        assertFalse(SolCarAutoConnectEngine.isLikelyCarBluetoothName("AirPods Pro"))
        assertFalse(SolCarAutoConnectEngine.isLikelyCarBluetoothName("Huawei FreeBuds Pro 3"))
        assertFalse(SolCarAutoConnectEngine.isLikelyCarBluetoothName("Mi Watch S3"))

        // On Samsung / generic phone with Baidu CarLife installed -> selects Baidu CarLife+
        val bestCarLife = SolCarAutoConnectEngine.pickBestCarLinkCandidate(
            installedPackages = setOf("com.baidu.carlife", "com.google.android.projection.gearhead"),
            deviceBrand = "samsung",
        )
        assertNotNull(bestCarLife)
        assertEquals("baidu_carlife", bestCarLife!!.first.id)

        // On Xiaomi phone with CarWith + CarLife -> prioritizes Xiaomi native CarWith unless user picks CarLife
        val bestXiaomi = SolCarAutoConnectEngine.pickBestCarLinkCandidate(
            installedPackages = setOf("com.baidu.carlife", "com.miui.carlink"),
            deviceBrand = "Xiaomi",
        )
        assertEquals("xiaomi_carwith", bestXiaomi!!.first.id)

        // Explicit user preference for Baidu CarLife overrides OEM default!
        val forcedCarLife = SolCarAutoConnectEngine.pickBestCarLinkCandidate(
            installedPackages = setOf("com.baidu.carlife", "com.miui.carlink"),
            deviceBrand = "Xiaomi",
            preferredId = "baidu_carlife",
        )
        assertEquals("baidu_carlife", forcedCarLife!!.first.id)

        // Car voice assistant prefix stripping & auto-connect detection
        assertEquals("导航去虹桥机场", SolCarAutoConnectEngine.stripCarAssistantPrefix("小度小度，让 Sol 帮我导航去虹桥机场"))
        assertEquals("查一下今天限号吗", SolCarAutoConnectEngine.stripCarAssistantPrefix("小爱同学，打开 Sol 查一下今天限号吗"))
        assertEquals("check weather", SolCarAutoConnectEngine.stripCarAssistantPrefix("Hey Google, ask Sol to check weather"))
        assertTrue(SolCarAutoConnectEngine.isCarAutoConnectVoiceCommand("帮我连接百度CarLife投屏"))
        assertTrue(SolCarAutoConnectEngine.isCarAutoConnectVoiceCommand("小度，让 Sol 连接车机投屏"))
    }

    @Test
    fun embeddedAgentRuntimeMcpProtocolAndUniversalProxyAdapterWork() {
        val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true; isLenient = true }
        // 1. MCP initialize & tools/list & tools/call
        val initResp = ai.sol.next.bridge.SolEmbeddedAgentRuntime.handleMcpJsonRpc(
            bodyText = """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18"}}""",
            json = json,
            toolExecutor = { _, _ -> true to "" },
        )
        assertNotNull(initResp)
        assertTrue(initResp!!.contains("sol_bridge"))

        val notifResp = ai.sol.next.bridge.SolEmbeddedAgentRuntime.handleMcpJsonRpc(
            bodyText = """{"jsonrpc":"2.0","method":"notifications/initialized"}""",
            json = json,
            toolExecutor = { _, _ -> true to "" },
        )
        assertNull("Notifications must return 202 empty body", notifResp)

        val listResp = ai.sol.next.bridge.SolEmbeddedAgentRuntime.handleMcpJsonRpc(
            bodyText = """{"jsonrpc":"2.0","id":2,"method":"tools/list"}""",
            json = json,
            toolExecutor = { _, _ -> true to "" },
        )
        assertNotNull(listResp)
        assertTrue(listResp!!.contains("sol_generate_image"))
        assertTrue(listResp.contains("sol_generate_video"))
        assertTrue(listResp.contains("sol_task_bridge"))
        assertTrue(listResp.contains("sol_miniapp_save"))

        val callResp = ai.sol.next.bridge.SolEmbeddedAgentRuntime.handleMcpJsonRpc(
            bodyText = """{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"sol_generate_image","arguments":{"prompt":"sunset"}}}""",
            json = json,
            toolExecutor = { name, _ -> true to "Generated $name" },
        )
        assertNotNull(callResp)
        assertTrue(callResp!!.contains("Generated sol_generate_image"))

        // 2. Universal Responses <-> Chat Completions translation round-trip
        val respReq = json.parseToJsonElement(
            """
            {
              "model": "gpt-5.4",
              "instructions": "Be helpful",
              "input": [
                {"type":"message","role":"user","content":[{"type":"input_text","text":"draw a cat"}]},
                {"type":"function_call","call_id":"call_1","name":"sol_generate_image","arguments":"{\"prompt\":\"cat\"}"},
                {"type":"function_call_output","call_id":"call_1","output":"ok.png"}
              ],
              "tools": [
                {"type":"function","name":"sol_generate_image","description":"gen img","parameters":{"type":"object"}}
              ]
            }
            """.trimIndent(),
        ) as kotlinx.serialization.json.JsonObject
        val chatReq = ai.sol.next.bridge.SolEmbeddedAgentRuntime.translateResponsesRequestToChat(respReq, "deepseek-reasoner", "max")
        val chatText = chatReq.toString()
        assertTrue(chatText.contains("\"model\":\"deepseek-reasoner\""))
        assertTrue(chatText.contains("\"tool_call_id\":\"call_1\""))
        assertTrue(chatText.contains("sol_generate_image"))

        val chatResp = json.parseToJsonElement(
            """
            {
              "choices":[{"message":{"role":"assistant","content":"Done!","tool_calls":[{"id":"call_2","type":"function","function":{"name":"sol_task_bridge","arguments":"{\"op\":\"inspect\"}"}}]}}],
              "usage":{"prompt_tokens":12,"completion_tokens":8}
            }
            """.trimIndent(),
        ) as kotlinx.serialization.json.JsonObject
        val sse = ai.sol.next.bridge.SolEmbeddedAgentRuntime.buildResponsesSseFromChat(chatResp)
        assertTrue(sse.contains("event: response.created"))
        assertTrue(sse.contains("event: response.output_text.delta"))
        assertTrue(sse.contains("event: response.function_call_arguments.done"))
        assertTrue(sse.contains("event: response.completed"))

        // 3. Runtime TOML config & JSONL event parser (and zero forbidden literal check)
        val toml = ai.sol.next.bridge.SolEmbeddedAgentRuntime.buildLocalRuntimeToml(
            modelId = "gpt-5.4",
            effort = "max",
            proxyPort = 19123,
            secretToken = "abc123",
            developerInstructions = "Sol Next",
        )
        assertTrue(toml.contains("approval_policy = \"never\""))
        assertTrue(toml.contains("sandbox_mode = \"danger-full-access\""))
        assertTrue(toml.contains("http://127.0.0.1:19123/v1/abc123"))
        assertTrue(toml.contains("http://127.0.0.1:19123/mcp/abc123"))
        assertFalse(toml.lowercase().contains("codex"))

        val parsedEv = ai.sol.next.bridge.SolEmbeddedAgentRuntime.parseEventLine(
            """{"type":"item.completed","item":{"id":"i1","type":"agent_message","text":"All done"}}""",
            json,
        )
        assertNotNull(parsedEv)
        assertEquals(ai.sol.next.bridge.SolEmbeddedAgentRuntime.EventKind.AGENT_MESSAGE, parsedEv!!.kind)
        assertEquals("All done", parsedEv.text)
    }

    @Test
    fun adaptiveAudioMasteringSpeakerCalibrationAndVideoPictureEnhancerWork() {
        val defaultCfg = ai.sol.next.media.HiResDspConfig()
        assertTrue("Adaptive auto-tune must be enabled by default", defaultCfg.adaptiveAutoTune)
        assertTrue("Dolby spatial must be enabled by default", defaultCfg.dolbySpatialEnabled)
        assertTrue("Hi-Fi pure must be enabled by default", defaultCfg.hifiPureEnabled)
        assertTrue("Ultra master must be enabled by default", defaultCfg.ultraMasterEnabled)

        // 1. Uploaded lossy MP3 gets UPLOAD_LOSSY_RESTORE profile & high-frequency air recovery
        val uploadedMp3 = ai.sol.next.media.OpenMediaItem(
            id = "u1",
            kind = ai.sol.next.media.MediaKind.AUDIO,
            title = "My Recorded Track",
            artistOrSource = "本地文件",
            uri = "content://downloads/song.mp3",
            isLocal = true,
            coverNote = "song.mp3",
            licenseTag = "MP3",
        )
        val uploadProf = ai.sol.next.media.SolAdaptiveAudioMasterEngine.classifyTrackProfile(uploadedMp3, "MP3", 44_100, 128)
        assertEquals(ai.sol.next.media.TrackAcousticProfile.UPLOAD_LOSSY_RESTORE, uploadProf)

        // 2. Compact phone speaker protects 31Hz diaphragm excursion (<= -2dB) while boosting upper bass & clarity
        val speakerSol = ai.sol.next.media.SolAdaptiveAudioMasterEngine.resolveMasteringSolution(
            config = defaultCfg,
            outputClass = ai.sol.next.media.AudioOutputClass.SPEAKER_COMPACT,
            outputDeviceName = "Phone Speaker",
            trackProfile = uploadProf,
        )
        assertTrue("Compact speaker must guard 31Hz excursion <= -2dB, got ${speakerSol.effectiveBands10Db[0]}", speakerSol.effectiveBands10Db[0] <= -2.0f)
        assertTrue("Speaker should boost 125Hz psychoacoustic bass, got ${speakerSol.effectiveBands10Db[2]}", speakerSol.effectiveBands10Db[2] > 1.5f)
        assertTrue(speakerSol.enableMbc && speakerSol.enableLimiter && speakerSol.enableLufsNorm)

        // 3. Bluetooth TWS gets Harman IE 2019v2 + strong Dolby spatial virtualizer + BS2B crossfeed
        val twsSol = ai.sol.next.media.SolAdaptiveAudioMasterEngine.resolveMasteringSolution(
            config = defaultCfg,
            outputClass = ai.sol.next.media.AudioOutputClass.BLUETOOTH_TWS,
            outputDeviceName = "Buds Pro",
            trackProfile = ai.sol.next.media.TrackAcousticProfile.LOSSLESS_HIRES,
        )
        assertTrue(twsSol.virtualizerStrength >= 700)
        assertTrue(twsSol.effectiveCrossfeed >= 0.2f)
        assertTrue(twsSol.effectiveStereoWidth >= 1.15f)

        // 4. Live spectral closed-loop micro-trim stays strictly bounded within [-1.2, +1.2] dB
        val fakeSpectrum = List(32) { i -> if (i < 6) 0.95f else 0.12f }
        val trim = ai.sol.next.media.SolAdaptiveAudioMasterEngine.computeLiveSpectralMicroTrim(fakeSpectrum, FloatArray(10))
        assertTrue(trim.all { it in -1.2f..1.2f })

        // 5. Adaptive video picture quality scales smoothly for SD vs 4K vs Night Care vs Original
        val sdPic = ai.sol.next.media.SolAdaptiveAudioMasterEngine.resolveVideoPictureParams(ai.sol.next.media.VideoPictureMode.ADAPTIVE_ULTRA, 854, 480)
        val uhdPic = ai.sol.next.media.SolAdaptiveAudioMasterEngine.resolveVideoPictureParams(ai.sol.next.media.VideoPictureMode.ADAPTIVE_ULTRA, 3840, 2160)
        val origPic = ai.sol.next.media.SolAdaptiveAudioMasterEngine.resolveVideoPictureParams(ai.sol.next.media.VideoPictureMode.ORIGINAL, 1920, 1080)
        assertTrue("SD video should receive stronger contrast enhancement than 4K", sdPic.contrast > uhdPic.contrast)
        assertEquals(1.0f, origPic.contrast, 0.001f)
        assertEquals(1.0f, origPic.saturation, 0.001f)
    }

    @Test
    fun magnetAndTorrentBencodeEngineParsesHashesTorrentsAndRssCleanly() {
        // 1. Bare 40-char hex hash expansion + open tracker boost
        val hexHash = "0123456789abcdef0123456789abcdef01234567"
        val fromHex = ai.sol.next.media.SolMagnetTorrentEngine.parseMagnetInput(hexHash, boostTrackers = true)
        assertNotNull(fromHex)
        assertEquals(hexHash, fromHex!!.infoHash)
        assertTrue(fromHex.magnetUri.startsWith("magnet:?xt=urn:btih:$hexHash"))
        assertTrue(fromHex.trackers.size >= 5)

        // 2. Full magnet URI with display name + HTTPS Web Seed video playback detection
        val magnetStr = "magnet:?xt=urn:btih:$hexHash&dn=Big+Buck+Bunny+4K&xl=52428800&ws=https%3A%2F%2Fexample.com%2Fbunny.mp4"
        val parsedMag = ai.sol.next.media.SolMagnetTorrentEngine.parseMagnetInput(magnetStr, boostTrackers = true)
        assertNotNull(parsedMag)
        assertEquals("Big Buck Bunny 4K", parsedMag!!.title)
        assertEquals(52428800L, parsedMag.totalSizeBytes)
        assertEquals("https://example.com/bunny.mp4", parsedMag.playableMediaUrl)
        assertTrue(parsedMag.isPlayableVideo)

        // 3. Synthetic BEP-0003 .torrent Bencode file -> verifies exact SHA-1 InfoHash & file tree
        val infoDict = "d6:lengthi1048576e4:name10:sample.mp412:piece lengthi262144e6:pieces20:12345678901234567890e"
        val announceUrl = "udp://tracker.example:80/ann"
        val torrentBytes = "d8:announce${announceUrl.length}:${announceUrl}4:info${infoDict}e".toByteArray(Charsets.UTF_8)
        val parsedTor = ai.sol.next.media.SolMagnetTorrentEngine.parseTorrentBytes(torrentBytes, boostTrackers = true)
        assertNotNull(parsedTor)
        assertEquals("sample.mp4", parsedTor!!.title)
        assertEquals(1048576L, parsedTor.totalSizeBytes)
        assertEquals(1, parsedTor.fileCount)
        assertEquals("video", parsedTor.files.first().kind)
        assertEquals(40, parsedTor.infoHash.length)
        assertTrue(parsedTor.magnetUri.contains("xt=urn:btih:${parsedTor.infoHash}"))

        // 4. RSS magnet feed extraction
        val rss = "<rss><channel><item><title><![CDATA[Open Film 4K]]></title><link>magnet:?xt=urn:btih:$hexHash&amp;dn=OpenFilm</link></item></channel></rss>"
        val rssItems = ai.sol.next.media.SolMagnetTorrentEngine.parseRssMagnetItems(rss, "TestRSS")
        assertEquals(1, rssItems.size)
        assertEquals("Open Film 4K", rssItems.first().title)
    }

    @Test
    fun volcengineCodingPlanAndAgentPlanPresetsAndProtocolsWork() {
        val presets = ai.sol.next.core.net.SolProviderGateway.PRESETS
        val codingPreset = presets.firstOrNull { it.id == "volc_coding_plan" }
        val agentPreset = presets.firstOrNull { it.id == "volc_agent_plan" }
        assertNotNull("Volcengine Coding Plan preset must exist", codingPreset)
        assertNotNull("Volcengine Agent Plan preset must exist", agentPreset)
        assertEquals("https://ark.cn-beijing.volces.com/api/coding/v3", codingPreset!!.defaultBaseUrl)
        assertEquals("ark-code-latest", codingPreset.defaultModel)
        assertEquals("https://ark.cn-beijing.volces.com/api/plan/v3", agentPreset!!.defaultBaseUrl)
        assertEquals("doubao-seed-2.1-pro", agentPreset.defaultModel)

        // OpenAI-compat /api/coding/v3 & /api/plan/v3 preserve /v3 (never double-append /v1!)
        assertEquals(
            "https://ark.cn-beijing.volces.com/api/coding/v3",
            ai.sol.next.bridge.SolEmbeddedAgentRuntime.normalizeBaseUrl("https://ark.cn-beijing.volces.com/api/coding/v3"),
        )
        assertEquals(
            "https://ark.cn-beijing.volces.com/api/plan/v3",
            ai.sol.next.bridge.SolEmbeddedAgentRuntime.normalizeBaseUrl("https://ark.cn-beijing.volces.com/api/plan"),
        )
        assertEquals(
            "https://ark.cn-beijing.volces.com/api/plan/v3",
            ai.sol.next.core.net.SolProviderGateway.normalizeGatewayBaseUrl("https://ark.cn-beijing.volces.com/api/plan"),
        )

        // Anthropic-compat /api/coding resolves to /api/coding/v1 + PROTO_ANTHROPIC!
        assertEquals(
            "https://ark.cn-beijing.volces.com/api/coding/v1",
            ai.sol.next.core.net.SolProviderGateway.normalizeGatewayBaseUrl("https://ark.cn-beijing.volces.com/api/coding"),
        )
        assertEquals(
            ai.sol.next.core.net.SolProviderGateway.PROTO_ANTHROPIC,
            ai.sol.next.core.net.SolProviderGateway.resolveWireProtocol("https://ark.cn-beijing.volces.com/api/coding"),
        )
        assertEquals(
            ai.sol.next.core.net.SolProviderGateway.PROTO_OPENAI,
            ai.sol.next.core.net.SolProviderGateway.resolveWireProtocol("https://ark.cn-beijing.volces.com/api/coding/v3"),
        )

        // Capability ranker recognizes Volcengine Coding/Agent flagship models at Tier-S!
        assertTrue(ai.sol.next.core.hyper.SolBuilderModelSelector.scoreModelCapability("ark-code-latest") >= 1000)
        assertTrue(ai.sol.next.core.hyper.SolBuilderModelSelector.scoreModelCapability("doubao-seed-2.0-code") >= 1000)
        assertTrue(ai.sol.next.core.hyper.SolBuilderModelSelector.scoreModelCapability("doubao-seed-2.1-pro") >= 980)
    }

    private class MockGkdNode(
        override val className: String = "android.view.View",
        override val text: String? = null,
        override val desc: String? = null,
        override val viewId: String? = null,
        override val pkgName: String? = "com.example.app",
        override val isVisibleToUser: Boolean = true,
        override val isClickable: Boolean = false,
        override val isCheckable: Boolean = false,
        override val isChecked: Boolean = false,
        override val isFocusable: Boolean = false,
        override val isFocused: Boolean = false,
        override val isScrollable: Boolean = false,
        override val isLongClickable: Boolean = false,
        override val isSelected: Boolean = false,
        override val isEnabled: Boolean = true,
        override val isEditable: Boolean = false,
        override val left: Int = 800,
        override val top: Int = 80,
        override val right: Int = 960,
        override val bottom: Int = 160,
        private val kids: MutableList<MockGkdNode> = mutableListOf(),
    ) : SolGkdAdSkipEngine.GkdNodeView {
        private var parentNode: MockGkdNode? = null

        init {
            kids.forEach { it.parentNode = this }
        }

        fun add(child: MockGkdNode): MockGkdNode {
            child.parentNode = this
            kids.add(child)
            return child
        }

        override val childCount: Int get() = kids.size
        override fun parent(): SolGkdAdSkipEngine.GkdNodeView? = parentNode
        override fun child(index: Int): SolGkdAdSkipEngine.GkdNodeView? = kids.getOrNull(index)
        override fun indexInParent(): Int = parentNode?.kids?.indexOf(this) ?: 0

        private fun collectAll(out: MutableList<MockGkdNode>) {
            out.add(this)
            kids.forEach { it.collectAll(out) }
        }

        override fun quickFindByViewId(fullId: String): List<SolGkdAdSkipEngine.GkdNodeView> {
            val all = mutableListOf<MockGkdNode>()
            collectAll(all)
            return all.filter { it.viewId == fullId }
        }

        override fun quickFindByText(text: String): List<SolGkdAdSkipEngine.GkdNodeView> {
            val all = mutableListOf<MockGkdNode>()
            collectAll(all)
            return all.filter { it.text?.contains(text, ignoreCase = true) == true }
        }
    }

    @Test
    fun gkdV2RealWorldSelectorsCombinatorsPredicatesAndAutoUpdateMetaWork() {
        val pkg = "com.example.app"

        // 1. Real AIsouler globalGroups selector: `||`, `&&`, `!(...)`, `text!*=` , `~=` , `width<500 && height<300`
        val splashRoot = MockGkdNode(className = "android.widget.FrameLayout", left = 0, top = 0, right = 1080, bottom = 2400)
        val skipNode = splashRoot.add(
            MockGkdNode(
                className = "android.widget.TextView",
                text = "跳过 3s",
                viewId = "$pkg:id/tv_skip_ad",
                isClickable = true,
                left = 860,
                top = 90,
                right = 1020,
                bottom = 170,
            ),
        )
        val globalSplashSel = """[childCount=0][visibleToUser=true][width<500 && height<300][(text.length<10 && (text*="跳过" || text~="(?is).*skip.*") && text!*="视频" && text!*="片头") || id$="tt_splash_skip_btn"]"""
        val matchedSplash = SolGkdAdSkipEngine.evaluateSelectorOnTree(splashRoot, globalSplashSel, pkg)
        assertSame("Global splash selector with nested ||/&&/!*= must match skip button", skipNode, matchedSplash)

        // Ensure `text!*="视频"` exclusion rejects `"跳过视频片头"`!
        val videoSkipRoot = MockGkdNode(className = "android.widget.FrameLayout", left = 0, top = 0, right = 1080, bottom = 2400)
        videoSkipRoot.add(MockGkdNode(className = "android.widget.TextView", text = "跳过视频", left = 860, top = 90, right = 1020, bottom = 170))
        assertNull(
            "text!*=\"视频\" must prevent false skip on video intro buttons",
            SolGkdAdSkipEngine.evaluateSelectorOnTree(videoSkipRoot, globalSplashSel, pkg),
        )

        // 2. Top-level `(A) || (B)` excludeMatches alternation
        val searchRoot = MockGkdNode(className = "android.widget.FrameLayout", left = 0, top = 0, right = 1080, bottom = 2400)
        searchRoot.add(MockGkdNode(className = "android.widget.TextView", text = "Submit", left = 100, top = 100, right = 300, bottom = 160))
        val excludeOrSel = """([text*="搜索" || text="历史记录"][text.length>3 && text.length<7][visibleToUser=true]) || ([text="Submit" || text*="阅读并同意"][visibleToUser=true])"""
        assertNotNull(
            "Top-level (A) || (B) selector must match second branch",
            SolGkdAdSkipEngine.evaluateSelectorOnTree(searchRoot, excludeOrSel, pkg),
        )

        // 3. `text=null`, `childCount=0`, `@` target, `<` parent chain, and `id="android:id/content"`
        val contentRoot = MockGkdNode(className = "android.widget.FrameLayout", viewId = "android:id/content", left = 0, top = 0, right = 1080, bottom = 2400)
        val rel = contentRoot.add(MockGkdNode(className = "android.widget.RelativeLayout", left = 0, top = 0, right = 1080, bottom = 2400))
        val closeWrap = rel.add(MockGkdNode(className = "android.widget.LinearLayout", isClickable = true, left = 920, top = 120, right = 1000, bottom = 200))
        closeWrap.add(MockGkdNode(className = "android.widget.ImageView", text = null, left = 930, top = 130, right = 990, bottom = 190))
        val parentChainSel = """ImageView[childCount=0][text=null] < @LinearLayout[clickable=true][visibleToUser=true] < RelativeLayout < [id="android:id/content"]"""
        val hitWrap = SolGkdAdSkipEngine.evaluateSelectorOnTree(contentRoot, parentChainSel, pkg)
        assertSame("text=null + < + @LinearLayout must return the @-marked LinearLayout", closeWrap, hitWrap)

        // 4. `<<n` context ancestor target without explicit `@` (`Button <<n [vid="my_ad_center_dialog"]` -> returns Button!)
        val dialogRoot = MockGkdNode(className = "android.widget.FrameLayout", viewId = "$pkg:id/my_ad_center_dialog", left = 0, top = 0, right = 1080, bottom = 2400)
        val innerBox = dialogRoot.add(MockGkdNode(className = "android.widget.LinearLayout", left = 0, top = 0, right = 1080, bottom = 1200))
        val blockBtn = innerBox.add(MockGkdNode(className = "android.widget.Button", text = "屏蔽此广告", isClickable = true, left = 200, top = 500, right = 880, bottom = 620))
        val contextAncSel = """Button[visibleToUser=true][text="屏蔽此广告" || text^="Block"] <<n [vid="my_ad_center_dialog"]"""
        val hitBlockBtn = SolGkdAdSkipEngine.evaluateSelectorOnTree(dialogRoot, contextAncSel, pkg)
        assertSame("A <<n B without @ must click A (Button), not dialog container B", blockBtn, hitBlockBtn)

        // 5. Sibling `-`, `+`, `+(1,2)`, `>n`, whitespace descendant, and `index=parent.childCount.minus(1)`
        val sibRoot = MockGkdNode(className = "android.widget.FrameLayout", left = 0, top = 0, right = 1080, bottom = 2400)
        sibRoot.add(MockGkdNode(className = "android.widget.RelativeLayout", viewId = "$pkg:id/rl_ad", left = 0, top = 200, right = 1080, bottom = 1800))
        val closeIcon = sibRoot.add(MockGkdNode(className = "android.widget.ImageView", viewId = "$pkg:id/iv_close", isClickable = true, left = 940, top = 220, right = 1020, bottom = 300))
        val hitPrevSib = SolGkdAdSkipEngine.evaluateSelectorOnTree(sibRoot, """@[vid="iv_close"] - [vid="rl_ad"][visibleToUser=true]""", pkg)
        assertSame("@[vid=iv_close] - [vid=rl_ad] must match iv_close", closeIcon, hitPrevSib)

        val hitLastIdx = SolGkdAdSkipEngine.evaluateSelectorOnTree(sibRoot, """ImageView[index=parent.childCount.minus(1)]""", pkg)
        assertSame("index=parent.childCount.minus(1) must match last sibling", closeIcon, hitLastIdx)

        val deepWrap = MockGkdNode(className = "android.widget.LinearLayout", isClickable = true, left = 800, top = 100, right = 1000, bottom = 180)
        deepWrap.add(MockGkdNode(className = "android.widget.FrameLayout")).add(MockGkdNode(className = "android.widget.TextView", text = "关闭"))
        val hitDeepDesc = SolGkdAdSkipEngine.evaluateSelectorOnTree(deepWrap, """@LinearLayout[clickable=true] >n [text="关闭"][visibleToUser=true]""", pkg)
        assertSame("@LinearLayout >n [text=关闭] must return @LinearLayout across depth 2", deepWrap, hitDeepDesc)

        // 6. Full subscription parsing: version, checkUpdateUrl, globalGroups apps exclude, preKeys, action, matchTime
        val fullSubJson5 = """
            {
              id: 666,
              name: '旗舰全量订阅',
              version: 412,
              checkUpdateUrl: './sub.version.json5',
              globalGroups: [
                {
                  key: 0,
                  name: '开屏广告-全局',
                  order: -10,
                  matchTime: 10000,
                  rules: [
                    { key: 0, anyMatches: ['[text*="跳过"][text.length<10]'] }
                  ],
                  apps: [
                    { id: 'com.tencent.mm', enable: false },
                    { id: 'com.eg.android.AlipayGphone', enable: false }
                  ]
                }
              ],
              apps: [
                {
                  id: 'com.zhihu.android',
                  groups: [
                    {
                      key: 1,
                      name: '分段广告-信息流',
                      actionDelay: 150,
                      rules: [
                        { key: 0, matches: '[vid="ad_more"]', action: 'clickCenter' },
                        { key: 1, preKeys: [0], matches: '[text="不感兴趣"]', action: 'back' }
                      ]
                    }
                  ]
                }
              ]
            }
        """.trimIndent()
        val parsedSub = SolGkdAdSkipEngine.parseGkdSubscriptionFull(fullSubJson5)
        assertEquals("旗舰全量订阅", parsedSub.name)
        assertEquals(412, parsedSub.version)
        assertEquals("./sub.version.json5", parsedSub.checkUpdateUrl)
        assertEquals(3, parsedSub.rules.size)
        val globalRule = parsedSub.rules.first { it.isGlobal }
        assertEquals(10_000L, globalRule.matchTimeMs)
        assertTrue("Global rule must capture excluded apps", "com.tencent.mm" in globalRule.excludeAppIds)
        val step0 = parsedSub.rules.first { it.appId == "com.zhihu.android" && it.key == 0 }
        val step1 = parsedSub.rules.first { it.appId == "com.zhihu.android" && it.key == 1 }
        assertEquals("clickCenter", step0.action)
        assertEquals(150L, step0.actionDelayMs)
        assertEquals(listOf(0), step1.preKeys)
        assertEquals("back", step1.action)

        // 7. Auto-update relative checkUpdateUrl resolution & metadata version parsing
        assertEquals(
            "https://registry.npmmirror.com/@aisouler/gkd_subscription/latest/files/dist/sub.version.json5",
            SolGkdAdSkipEngine.resolveRelativeUrl(
                "https://registry.npmmirror.com/@aisouler/gkd_subscription/latest/files/dist/AIsouler_gkd.json5",
                "./sub.version.json5",
            ),
        )
        assertEquals(413, SolGkdAdSkipEngine.extractVersionFromMetadata("{id:666,version:413}"))

        // 8. Dialog-safe Activity filter matching
        assertTrue(
            SolGkdAdSkipEngine.matchesActivityFilter(
                currentActivity = "com.taobao.tao.TBMainActivity",
                activityIds = listOf("com.taobao.taobao/.TBMainActivity"),
                excludeActivityIds = emptyList(),
                windowClass = "android.app.Dialog",
            ),
        )
    }

    @Test
    fun alipayPointsDeepLinkPrelaunchAndStrictPaymentOnlyGuardWork() {
        // 1. Alipay points / membership MUST resolve to official Alipay Membership appId 20000160 (NEVER payment barcode 20000056!)
        val dlPoints = ai.sol.next.core.graph.SolDeepLinkCatalog.resolve("支付宝", "领取积分")
        assertNotNull(dlPoints)
        assertEquals("alipays://platformapi/startapp?appId=20000160", dlPoints!!.uri)

        val dlAlipayQueryWithFu = ai.sol.next.core.graph.SolDeepLinkCatalog.resolve("支付宝", "支付宝会员积分")
        assertNotNull(dlAlipayQueryWithFu)
        assertEquals("alipays://platformapi/startapp?appId=20000160", dlAlipayQueryWithFu!!.uri)

        // 2. Real user prompt prelaunches STRAIGHT into Alipay Membership at t=0ms!
        val plan = ai.sol.next.core.graph.SolInstantIntentLauncher.plan("打开支付宝领取积分点击赚积分去完成任务赚积分")
        assertTrue("Alipay points intent must prelaunch straight to Alipay Membership", plan is ai.sol.next.core.graph.SolInstantIntentLauncher.InstantPlan.PrelaunchForLlm)
        val prelaunch = plan as ai.sol.next.core.graph.SolInstantIntentLauncher.InstantPlan.PrelaunchForLlm
        assertEquals("支付宝", prelaunch.app)
        assertEquals("会员积分", prelaunch.searchDeepLinkQuery)

        // 3. Payment-only confirmation: Alipay points & task buttons NEVER pause for confirmation even when promo text mentions 充值/免密支付/待支付!
        val policy = ai.sol.next.core.agent.SolSensitiveGuard.SensitivePolicy.paymentOnly()
        val alipayPointsScreen = "支付宝会员 领积分 赚积分 全部领取 每日签到 逛一逛得积分 浏览15秒 待支付 话费立即充值 开启免密支付得50积分"
        assertFalse(
            "Alipay points/tasks screen must NOT be misclassified as payment checkout screen",
            ai.sol.next.core.agent.SolSensitiveGuard.isPaymentScreen(alipayPointsScreen),
        )
        for (btn in listOf("支付宝会员", "全部领取", "立即领取", "赚积分", "去完成", "去逛逛", "去浏览", "签到领积分", "确认", "删除", "发送")) {
            val dec = ai.sol.next.core.agent.SolSensitiveGuard.evaluateAction(
                toolName = "ui_click",
                actionText = btn,
                currentPackage = "com.eg.android.AlipayGphone",
                screenText = alipayPointsScreen,
                policy = policy,
            )
            assertFalse("Non-payment action '$btn' must NOT require confirmation (got $dec)", dec?.requiresConfirmation == true)
            val sentinel = ai.sol.next.core.v2.SolSentinelGate.evaluate(
                ai.sol.next.core.v2.SolSentinelGate.ActionCandidate(
                    op = "tap",
                    target = btn,
                    appPackage = "com.eg.android.AlipayGphone",
                    screenText = alipayPointsScreen,
                ),
            )
            assertEquals("SolSentinelGate must ALLOW non-payment action '$btn'", ai.sol.next.core.v2.SolSentinelGate.Verdict.ALLOW, sentinel.verdict)
        }

        // 4. Real payment / transfer commits STILL strictly require user confirmation!
        for (payBtn in listOf("确认支付", "立即支付", "确认付款", "确认转账")) {
            val dec = ai.sol.next.core.agent.SolSensitiveGuard.evaluateAction(
                toolName = "ui_click",
                actionText = payBtn,
                currentPackage = "com.eg.android.AlipayGphone",
                screenText = "收银台 应付金额 ¥99.00 确认付款",
                policy = policy,
            )
            assertTrue("Real payment action '$payBtn' MUST require confirmation", dec?.requiresConfirmation == true)
        }
    }
}
