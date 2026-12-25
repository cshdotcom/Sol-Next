/*
 * Copyright (c) 2026 Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.skydive

import ai.sol.next.bg.SkydiveFrameGrid
import ai.sol.next.core.net.SolProviderGateway as Gateway
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SkydiveLiveFrameAndCodexTest {

    private fun grid(fill: Int, patch: Map<Pair<Int, Int>, Int> = emptyMap()): ByteArray {
        val out = ByteArray(SkydiveFrameGrid.GRID_SIZE) { fill.toByte() }
        for ((coord, v) in patch) {
            out[coord.second * SkydiveFrameGrid.GRID_DIM + coord.first] = v.toByte()
        }
        return out
    }

    @Test
    fun dirtyRectAndMotionRingTrackVisualChangesAndTemporalPrompt() {
        val base = grid(40)
        // Mutate a popup box at grid cols 2..5, rows 3..5 => norm [250,375..750,750]
        val popupPatch = buildMap {
            for (y in 3..5) for (x in 2..5) put((x to y), 200)
        }
        val moved = grid(40, popupPatch)

        val (diffCells, rect) = SkydiveLiveFrameAnalyzer.computeDirtyRect(base, moved)
        assertEquals(12, diffCells)
        assertEquals(DirtyRectNorm(250, 375, 750, 750), rect)

        val ring = SkydiveLiveFrameRing(maxEvents = 4, settleQuietMs = 150L)
        val t0 = ring.onFrame(1L, 1_000L, base, "com.taobao.taobao", "win1")
        assertTrue(t0.changed)
        assertTrue(t0.majorChange)
        assertEquals(LiveMotionState.MAJOR_SCENE_CHANGE, t0.motionState)

        val t1 = ring.onFrame(2L, 1_250L, moved, "com.taobao.taobao", "win1")
        assertTrue(t1.changed)
        assertEquals(12, t1.diffCells)
        assertEquals(LiveMotionState.TRANSITIONING, t1.motionState)

        // Quiet frame 200ms later settles cleanly!
        val t2 = ring.onFrame(3L, 1_450L, moved, "com.taobao.taobao", "win1")
        assertFalse(t2.changed)
        assertTrue(t2.justSettled)
        assertEquals(LiveMotionState.STABLE, t2.motionState)

        val prompt = ring.formatTemporalPromptBlock(nowMs = 1_550L, currentFrameEpoch = 3L, currentPackage = "com.taobao.taobao")
        assertTrue(prompt.contains("LIVE_FRAME_STREAM (frame=#3, pkg=com.taobao.taobao, motion=STABLE):"))
        assertTrue(prompt.contains("delta=12/64 [250,375..750,750]"))
    }

    @Test
    fun system1RescuesDriftedNonSensitiveTargetAndRejectsProtectedTargets() {
        val elBefore = SolSpatialScreenMap.SpatialElement(
            id = "3", text = "加入购物车", role = "btn",
            cx = 700, cy = 800, left = 560, top = 760, right = 840, bottom = 840,
            clickable = true, editable = false, scrollable = false, checked = null, focused = false,
            source = SolSpatialScreenMap.Source.UI_TREE,
        )
        val elAfterShifted = elBefore.copy(
            id = "5", cy = 890, top = 850, bottom = 930,
        )
        val snapBefore = SolSpatialScreenMap.buildSnapshot("com.taobao.taobao", 1080, 2400, listOf(elBefore), false, false)
        val snapAfter = SolSpatialScreenMap.buildSnapshot("com.taobao.taobao", 1080, 2400, listOf(elAfterShifted), false, false)

        val planned = SolUniversalSkydiveEngine.ActionInstruction(
            type = "click", x = 700, y = 800, hasCoords = true, elementId = 3, targetLabel = "加入购物车",
        )
        val rescued = SkydiveLiveFrameAnalyzer.rescueDriftedTarget(planned, snapBefore, snapAfter)
        assertNotNull(rescued)
        assertEquals(700, rescued!!.x)
        assertEquals(890, rescued.y)
        assertEquals(5, rescued.elementId)

        // Protected payment button must NEVER be rescued automatically!
        val payBefore = elBefore.copy(id = "7", text = "立即支付")
        val payAfter = payBefore.copy(id = "9", cy = 890, top = 850, bottom = 930)
        val paySnapBefore = SolSpatialScreenMap.buildSnapshot("com.taobao.taobao", 1080, 2400, listOf(payBefore), false, false)
        val paySnapAfter = SolSpatialScreenMap.buildSnapshot("com.taobao.taobao", 1080, 2400, listOf(payAfter), false, false)
        assertNull(
            SkydiveLiveFrameAnalyzer.rescueDriftedTarget(
                SolUniversalSkydiveEngine.ActionInstruction(type = "click", x = 700, y = 800, hasCoords = true, elementId = 7),
                paySnapBefore,
                paySnapAfter,
            ),
        )
    }

    @Test
    fun system1SplashSkipDetectorMatchesCornerSkipAndRejectsSensitiveDialogs() {
        val skipChip = SolSpatialScreenMap.SpatialElement(
            id = "1", text = "跳过 3s", role = "btn",
            cx = 900, cy = 90, left = 820, top = 60, right = 980, bottom = 120,
            clickable = true, editable = false, scrollable = false, checked = null, focused = false,
            source = SolSpatialScreenMap.Source.UI_TREE,
        )
        val splashSnap = SolSpatialScreenMap.buildSnapshot("com.taobao.taobao", 1080, 2400, listOf(skipChip), false, false)
        assertEquals(skipChip, SkydiveLiveFrameAnalyzer.detectSplashSkipCandidate(splashSnap))

        // If a sensitive/permission prompt is present alongside a skip label, must refuse!
        val allowBtn = skipChip.copy(id = "2", text = "允许获取位置", cx = 500, cy = 600)
        val sensitiveSnap = SolSpatialScreenMap.buildSnapshot("com.taobao.taobao", 1080, 2400, listOf(skipChip, allowBtn), false, false)
        assertNull(SkydiveLiveFrameAnalyzer.detectSplashSkipCandidate(sensitiveSnap))
    }

    @Test
    fun liveVideoProtocolDetectsOpenLiveBackendsAndParsesFramesAndTools() {
        // Gemini Live detection & endpoint URL
        assertEquals(
            LiveVideoBackend.GEMINI_LIVE,
            SkydiveLiveVideoProtocol.detectBackend(
                Gateway.PROTO_GEMINI,
                "https://generativelanguage.googleapis.com",
                "gemini-2.5-flash-native-audio-preview",
            ),
        )
        // Standard non-live Gemini & DeepSeek stay on Track 2+3 (returns null)
        assertNull(
            SkydiveLiveVideoProtocol.detectBackend(
                Gateway.PROTO_GEMINI,
                "https://generativelanguage.googleapis.com",
                "gemini-2.5-pro",
            ),
        )
        assertNull(
            SkydiveLiveVideoProtocol.detectBackend(
                Gateway.PROTO_OPENAI,
                "https://api.deepseek.com/v1",
                "deepseek-chat",
            ),
        )
        // OpenAI / Qwen-Omni / GLM Realtime BYOK detection
        assertEquals(
            LiveVideoBackend.OPENAI_REALTIME,
            SkydiveLiveVideoProtocol.detectBackend(
                Gateway.PROTO_OPENAI,
                "https://dashscope.aliyuncs.com/compatible-mode/v1",
                "qwen-omni-realtime",
            ),
        )
        assertEquals(
            LiveVideoBackend.OPENAI_REALTIME,
            SkydiveLiveVideoProtocol.detectBackend(
                Gateway.PROTO_OPENAI,
                "https://open.bigmodel.cn/api/paas/v4",
                "glm-realtime",
            ),
        )

        val geminiEp = SkydiveLiveVideoProtocol.buildEndpointUrl(
            LiveVideoBackend.GEMINI_LIVE,
            "https://generativelanguage.googleapis.com/v1beta",
            "test-api-key",
            "gemini-2.0-flash-exp",
        )
        assertNotNull(geminiEp)
        assertTrue(geminiEp!!.first.contains("BidiGenerateContent"))
        assertTrue(geminiEp.first.contains("key=test-api-key"))

        // Adaptive frame pacer: 0 frames when static & idle, pushes on major change >=250ms, blocks on backpressure
        assertTrue(SkydiveLiveVideoProtocol.shouldPushFrame(1_000L, 0L, -1L, 1L, 0, false, 0L, false))
        assertFalse(SkydiveLiveVideoProtocol.shouldPushFrame(1_200L, 1_000L, 1L, 1L, 0, false, 0L, true))
        assertTrue(SkydiveLiveVideoProtocol.shouldPushFrame(1_300L, 1_000L, 1L, 2L, 20, true, 0L, false))
        assertFalse(SkydiveLiveVideoProtocol.shouldPushFrame(1_300L, 1_000L, 1L, 2L, 20, true, 600_000L, false))

        // Parse Gemini Live toolCall -> StepDecision
        val geminiToolMsg = """{"toolCall":{"functionCalls":[{"id":"c1","name":"phone_action","args":{"type":"open_app","text":"淘宝","label":"打开淘宝","say":"正在打开淘宝"}}]}}"""
        val events = SkydiveLiveVideoProtocol.parseServerEvent(LiveVideoBackend.GEMINI_LIVE, geminiToolMsg)
        assertEquals(1, events.size)
        val tc = events[0] as LiveServerEvent.ToolCall
        val decision = SkydiveLiveVideoProtocol.toolCallToDecision(tc.argsJson)
        assertNotNull(decision)
        assertEquals("open_app", decision!!.action.type)
        assertEquals("淘宝", decision.action.text)
    }

    @Test
    fun codexHandoffActionParsesAndMatchesInstantVoiceReflex() {
        val parsed = SolUniversalSkydiveEngine.parseDecision(
            """{"action":{"type":"codex_handoff","text":"整理淘宝查到的三款耳机比价表"},"label":"交给 Codex","say":"已同步到 Codex 对话框"}""",
        )
        assertNotNull(parsed)
        assertEquals("codex_handoff", parsed!!.action.type)
        assertEquals("整理淘宝查到的三款耳机比价表", parsed.action.text)
        assertFalse(SkydiveVoiceActionSync.shouldSpeakBeforeAction("codex_handoff"))
        for ((input, body) in listOf(
            "交给 Codex：检查 FooBar.kt" to "检查 FooBar.kt",
            "同步到对话框：EchoID" to "EchoID",
            "交给 CODEX：Hello!" to "Hello!",
        )) {
            assertEquals(body, SolUniversalSkydiveEngine.matchInstantReflex(input)?.action?.text)
        }

        val reflex = SolUniversalSkydiveEngine.matchInstantReflex("交给codex把刚才价格做成表格")
        assertNotNull(reflex)
        assertEquals("codex_handoff", reflex!!.action.type)
        assertEquals("把刚才价格做成表格", reflex.action.text)

        val snap = SolSpatialScreenMap.buildSnapshot("com.taobao.taobao", 1080, 2400, emptyList(), false, false)
        val prompt = SolUniversalSkydiveEngine.buildUserPrompt(
            goal = "查耳机价格",
            screen = snap,
            history = emptyList(),
            stepIndex = 1,
            maxSteps = 22,
            hasImageAttached = false,
            liveFrameStream = "LIVE_FRAME_STREAM (frame=#5, pkg=com.taobao.taobao, motion=STABLE):",
        )
        assertTrue(prompt.contains("LIVE_FRAME_STREAM (frame=#5"))
    }
}
