/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.core.agent

import ai.sol.next.core.graph.SolNegativeSampleStore
import ai.sol.next.core.graph.SolUiAnchorCache
import ai.sol.next.core.hyper.SolBlockerStateMachine
import ai.sol.next.core.net.SolMeshClient
import ai.sol.next.core.net.SolUniversalModelAdapter
import ai.sol.next.core.v2.SolAnyModelMasterEngine
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class SolDeepResearchHardeningTest {

    private fun sampleSnap(): UiSnapshot = UiSnapshot(
        snapshotId = 100L,
        pkg = "com.example.shop",
        activity = ".HomeActivity",
        structuralHash = "h1",
        elements = listOf(
            UiElement(1, "input", "搜索商品", bounds = UiBounds(80, 50, 760, 120), clickable = true, editable = true),
            UiElement(2, "button", "购物车", bounds = UiBounds(780, 50, 960, 120), clickable = true),
            UiElement(3, "button", "下一步", bounds = UiBounds(100, 820, 480, 900), clickable = true, enabled = false),
            UiElement(4, "button", "确认支付", bounds = UiBounds(520, 820, 920, 900), clickable = true),
        ),
    )

    @Test
    fun validatorRejectsInvalidOrDisabledAutoHealsSafeDriftAndBlocksE3CommitRebind() {
        val snap = sampleSnap()

        // 1. Out-of-range #id with no text hint -> Rejected with legal suggested IDs
        val invalid = SolGroundedActionValidator.validateAndHeal(
            toolName = "ui_click",
            args = buildJsonObject { put("id", 99) },
            snapshot = snap,
        )
        assertTrue(invalid is SolGroundedActionValidator.Verdict.Rejected)
        val rejInvalid = invalid as SolGroundedActionValidator.Verdict.Rejected
        assertEquals(SolGroundedActionValidator.RejectCode.INVALID_ELEMENT_ID, rejInvalid.code)
        assertTrue(rejInvalid.suggestedIds.isNotEmpty())

        // 2. Disabled element #3 -> Rejected cleanly before OS IPC
        val disabled = SolGroundedActionValidator.validateAndHeal(
            toolName = "ui_click",
            args = buildJsonObject { put("id", 3) },
            snapshot = snap,
        )
        assertTrue(disabled is SolGroundedActionValidator.Verdict.Rejected)
        assertEquals(SolGroundedActionValidator.RejectCode.DISABLED_ELEMENT, (disabled as SolGroundedActionValidator.Verdict.Rejected).code)

        // 3. Drifted #id (says #99 but text="购物车", safe <= E2_STAGED) -> AutoHealed to #2!
        val healed = SolGroundedActionValidator.validateAndHeal(
            toolName = "ui_click",
            args = buildJsonObject { put("id", 99); put("text", "购物车") },
            snapshot = snap,
        )
        assertTrue("Safe drifted target should auto-heal", healed is SolGroundedActionValidator.Verdict.AutoHealed)
        val ah = healed as SolGroundedActionValidator.Verdict.AutoHealed
        assertEquals(2, ah.healedId)
        assertEquals(2, ah.args["id"]?.jsonPrimitive?.int)

        // 4. Drifted #id toward E3_COMMIT ("确认支付") -> NEVER silently auto-rebound!
        val blockedCommit = SolGroundedActionValidator.validateAndHeal(
            toolName = "ui_click",
            args = buildJsonObject { put("id", 99); put("text", "确认支付") },
            snapshot = snap,
        )
        assertTrue("E3_COMMIT rebind must be blocked", blockedCommit is SolGroundedActionValidator.Verdict.Rejected)
        assertEquals(
            SolGroundedActionValidator.RejectCode.EFFECT_ESCALATION_BLOCKED,
            (blockedCommit as SolGroundedActionValidator.Verdict.Rejected).code,
        )
    }

    @Test
    fun validatorCanonicalizesFloatPointBox2dAndUiTarsStartBoxCoords() {
        val floatCanon = SolGroundedActionValidator.canonicalizeCoordinates(
            buildJsonObject { put("x", 0.69); put("y", 0.545) },
        )
        assertEquals(689, floatCanon["x"]?.jsonPrimitive?.int)
        assertEquals(544, floatCanon["y"]?.jsonPrimitive?.int)

        val pointCanon = SolGroundedActionValidator.canonicalizeCoordinates(
            buildJsonObject {
                put("point", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive(320)); add(kotlinx.serialization.json.JsonPrimitive(710)) })
            },
        )
        assertEquals(320, pointCanon["x"]?.jsonPrimitive?.int)
        assertEquals(710, pointCanon["y"]?.jsonPrimitive?.int)

        // Gemini/Gemma box_2d = [ymin, xmin, ymax, xmax]
        val boxCanon = SolGroundedActionValidator.canonicalizeCoordinates(
            buildJsonObject {
                put(
                    "box_2d",
                    buildJsonArray {
                        add(kotlinx.serialization.json.JsonPrimitive(200))
                        add(kotlinx.serialization.json.JsonPrimitive(100))
                        add(kotlinx.serialization.json.JsonPrimitive(400))
                        add(kotlinx.serialization.json.JsonPrimitive(500))
                    },
                )
            },
        )
        assertEquals(300, boxCanon["x"]?.jsonPrimitive?.int)
        assertEquals(300, boxCanon["y"]?.jsonPrimitive?.int)
    }

    @Test
    fun anyModelMasterRecoversUiTarsPythonicSelectsCompactSchemaAndRepairsConcatenatedJson() {
        val uiTarsReply = "Thought: click the center button.\nAction: click(start_box='(420, 680)')"
        val recovered = SolAnyModelMasterEngine.recoverActionsFromText(uiTarsReply)
        assertEquals(1, recovered.size)
        val (name, argsJson) = SolAnyModelMasterEngine.normalizeGroundedToolName(recovered[0].name, recovered[0].argumentsJson)
        assertEquals("ui_click", name)
        assertTrue(argsJson.contains("420"))
        assertTrue(argsJson.contains("680"))

        assertEquals(
            SolAnyModelMasterEngine.ToolSchemaTier.COMPACT_8_FLAT,
            SolAnyModelMasterEngine.selectSchemaTier("http://127.0.0.1:11434/v1", "qwen2.5:7b"),
        )
        assertEquals(
            SolAnyModelMasterEngine.ToolSchemaTier.COMPACT_8_FLAT,
            SolAnyModelMasterEngine.selectSchemaTier("https://api.example.com/v1", "gemma-3-12b-it"),
        )

        // Concatenated JSON & double-encoded JSON repair
        val concatRepaired = SolUniversalModelAdapter.repairToolArgsJson("""{"id":3}{"id":3}""")
        assertEquals("""{"id":3}""", concatRepaired)
        val doubleEncoded = SolUniversalModelAdapter.repairToolArgsJson(""""{\"id\": 7, \"text\": \"搜索\"}"""")
        val parsed = Json.parseToJsonElement(doubleEncoded) as kotlinx.serialization.json.JsonObject
        assertEquals(7, parsed["id"]?.jsonPrimitive?.int)
    }

    @Test
    fun negativeSampleStoreUsesExponentialCooldownAndUiAnchorCacheEnforcesActivityAndWilsonLcb() {
        var now = 1_000_000L
        val negStore = SolNegativeSampleStore(backingFile = null, nowMsProvider = { now })
        // Method failure exponential cooldown: 1st miss -> 30s short probe (NOT 6h ban!)
        negStore.recordMethodFailure("com.app", ".Main", "b1", "TYPE", "ACTION_SET_TEXT", "search")
        assertTrue(negStore.shouldSkipMethod("com.app", ".Main", "b1", "TYPE", "ACTION_SET_TEXT", "search"))
        now += 35_000L
        assertFalse("First-miss 30s cooldown must expire cleanly", negStore.shouldSkipMethod("com.app", ".Main", "b1", "TYPE", "ACTION_SET_TEXT", "search"))

        // Second miss -> escalates cooldown to >= 2 minutes
        negStore.recordMethodFailure("com.app", ".Main", "b1", "TYPE", "ACTION_SET_TEXT", "search")
        now += 40_000L
        assertTrue("Second-miss backoff must exceed 30s", negStore.shouldSkipMethod("com.app", ".Main", "b1", "TYPE", "ACTION_SET_TEXT", "search"))

        // Dead tap requires 2 hits before active blacklisting
        assertFalse(negStore.recordDeadTap("com.app", ".Main", "b1", 500, 500))
        assertTrue(negStore.recordDeadTap("com.app", ".Main", "b1", 500, 500))
        assertTrue(negStore.isTapBlacklisted("com.app", ".Main", "b1", 500, 500))

        // UiAnchorCache activity isolation & Wilson 95% LCB
        val anchorCache = SolUiAnchorCache(backingFile = null, nowMsProvider = { now })
        anchorCache.recordSuccess("com.app", "搜索", 120, 80, activity = ".HomeActivity")
        anchorCache.recordSuccess("com.app", "搜索", 122, 82, activity = ".HomeActivity")
        assertNotNull(anchorCache.lookupTrusted("com.app", "搜索", activity = ".HomeActivity"))
        assertNull("Different activity must NOT collide", anchorCache.lookupTrusted("com.app", "搜索", activity = ".SettingsActivity"))
        assertTrue(SolUiAnchorCache.wilsonLowerBound(10, 10) > 0.70)
        assertTrue(SolUiAnchorCache.wilsonLowerBound(1, 5) < 0.55)
    }

    @Test
    fun goalGraphRejectsStaticScreenFalsePositivesReflexionPersistsAndDenseFeedPreventsFalseBlocker() {
        val graph = SolGoalGraphEngine(
            rootGoal = "打开设置并开启深色模式",
            clauses = listOf("打开设置", "开启深色模式"),
        )
        // Milestone 1 done
        graph.observeProgress("app_open", "设置", "✓ 已打开设置", true, "com.android.settings", "深色模式 开关", "")
        assertEquals(1, graph.completedCount())

        // Static screen text contains "深色", but ui_click produced ZERO diff (diffChanged=false) -> MUST NOT mark milestone 2 done!
        graph.observeProgress(
            toolName = "ui_click",
            toolArgs = "#5",
            toolOutput = "已点击 #5",
            toolOk = true,
            currentPkg = "com.android.settings",
            screenText = "深色模式 已关闭",
            notesText = "",
            diffChanged = false,
        )
        assertEquals("Zero-diff click must NOT falsely complete UI mutation milestone", 1, graph.completedCount())

        // Reflexion memory export & restore
        val mem = SolReflexionMemory()
        mem.recordFailure("pkg|act|h1", 2, "ui_click(#5)", "no_change_x2")
        val block = mem.formatPromptBlock("pkg|act|h1", 2)
        assertTrue(block.contains("Reflexion") && block.contains("ui_click(#5)"))
        val restored = SolReflexionMemory()
        restored.restoreLessons(mem.exportLessons())
        assertEquals(1, restored.size())

        // Dense feed blocker requires 2 consecutive hits before HANDOFF_TO_USER
        val firstDense = SolBlockerStateMachine.assess(
            screenOrDomText = "发现更多内容 请先登录 首页 推荐 关注 购物车 订单",
            elementCount = 24,
            consecutiveBlockerHits = 1,
        )
        assertEquals(SolBlockerStateMachine.RecoveryAction.CONTINUE, firstDense.action)
        val secondDense = SolBlockerStateMachine.assess(
            screenOrDomText = "发现更多内容 请先登录 首页 推荐 关注 购物车 订单",
            elementCount = 24,
            consecutiveBlockerHits = 2,
        )
        assertEquals(SolBlockerStateMachine.RecoveryAction.HANDOFF_TO_USER, secondDense.action)
    }

    @Test
    fun pureTextModelTransparentlyReceivesDistilledVisualSceneViaVisionDistiller() = runBlocking {
        val server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody("""{"choices":[{"message":{"role":"assistant","content":"画面正中是一位穿蓝衣的男士，坐标 [350,200,680,780]。"}}]}"""),
        )
        server.start()
        try {
            val mesh = SolMeshClient(
                routerBaseUrl = "",
                deepseekBaseUrl = server.url("/v1").toString().trimEnd('/'),
                deepseekApiKey = "sk-text-only-test-key",
                primaryBaseUrlProvider = { server.url("/v1").toString().trimEnd('/') },
                primaryApiKeyProvider = { "sk-text-only-test-key" },
                primaryModelProvider = { "deepseek-ai/DeepSeek-V3" },
            )
            assertFalse("DeepSeek-V3 must be classified as pure text-only", mesh.isVisionSupported())
            var distillerCalled = false
            mesh.visionDistiller = { _, _, _ ->
                distillerCalled = true
                "【画面人物】正中有一位穿蓝色短袖的微胖男士，位置 box=[350,200,680,780]。"
            }

            val reply = mesh.quickChat(
                systemPrompt = "你是视觉助手",
                userText = "中间那个胖胖的男的穿什么衣服？",
                imageBase64Png = "iVBORw0KGgo=",
                imageMime = "image/jpeg",
            )
            assertTrue("visionDistiller MUST run automatically for pure text model", distillerCalled)
            assertTrue(reply.contains("蓝衣"))
            val recordedBody = server.takeRequest().body.readUtf8()
            assertFalse("Pure text model wire payload must NEVER send image_url", recordedBody.contains("image_url"))
            assertTrue("Pure text model wire payload must receive distilled visual scene", recordedBody.contains("跨模态视觉解析"))
            assertTrue(recordedBody.contains("蓝色短袖"))
        } finally {
            server.shutdown()
        }
    }
}
