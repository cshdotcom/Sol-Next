/* Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0 */
package ai.sol.next.skydive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SolUniversalSkydiveEngineStreamingTest {
    @Test fun earlySayWaitsForUsefulPrefixOrClauseBoundary() {
        assertNull(SolUniversalSkydiveEngine.extractEarlySay("{\"say\":\"好\""))
        assertEquals(
            "好的，",
            SolUniversalSkydiveEngine.extractEarlySay("{\"say\":\"好的，正在打开"),
        )
        assertEquals(
            "请稍等。",
            SolUniversalSkydiveEngine.extractEarlySay("{\"say\":\"请稍等。"),
        )
        assertNull(SolUniversalSkydiveEngine.extractEarlySay("<think>分析中 {\"say\":\"忽略"))
        assertEquals(
            "正在启动实时操控请再稍等片刻",
            SolUniversalSkydiveEngine.extractEarlySay("{\"say\":\"正在启动实时操控请再稍等片刻"),
        )
    }

    @Test fun completedActionCanBeExtractedBeforeOuterJsonCloses() {
        val result = SolUniversalSkydiveEngine.extractCompletedStreamingAction(
            """{"say":"打开页面","action":{"type":"click","x":430,"y":520},"steps":[""",
        )
        assertEquals("click", result?.action?.type)
        assertEquals(430, result?.action?.x)
        assertFalse(result?.fromSteps ?: true)
    }

    @Test fun firstCompletedStepCanBeExtractedAndInvalidActionIsRejected() {
        val result = SolUniversalSkydiveEngine.extractCompletedStreamingAction(
            """{"steps":[{"type":"type_text","text":"hi } there","x":500,"y":400}""",
        )
        assertEquals("type_text", result?.action?.type)
        assertEquals("hi } there", result?.action?.text)
        assertTrue(result?.fromSteps ?: false)

        assertNull(
            SolUniversalSkydiveEngine.extractCompletedStreamingAction(
                """{"action":{"type":"delete_everything","x":1,"y":2}}""",
            ),
        )
    }

    @Test fun actionObjectMustBeClosedBeforeItCanBeDispatched() {
        assertNull(
            SolUniversalSkydiveEngine.extractCompletedStreamingAction(
                """{"action":{"type":"click","x":500,"y":500""",
            ),
        )
    }

    @Test fun reflexesCoverCommonFeedCommandsAndKnownAppAliases() {
        assertEquals("scroll", SolUniversalSkydiveEngine.matchInstantReflex("下一条")?.action?.type)
        assertEquals("scroll", SolUniversalSkydiveEngine.matchInstantReflex("划走")?.action?.type)
        assertEquals("open_app", SolUniversalSkydiveEngine.matchInstantReflex("打开 YouTube")?.action?.type)
        val tapSkip = SolUniversalSkydiveEngine.matchScreenAwareReflex(
            "点跳过",
            SolSpatialScreenMap.buildSnapshot(
                "com.demo", 720, 1600,
                listOf(SolSpatialScreenMap.SpatialElement(
                    id = "skip", role = "btn", text = "跳过广告", cx = 900, cy = 70,
                    left = 840, top = 40, right = 960, bottom = 100, clickable = true, editable = false,
                    scrollable = false, checked = null, focused = false,
                    source = SolSpatialScreenMap.Source.UI_TREE,
                )),
                hasWebView = false, keyboardVisible = false,
            ),
        )
        assertEquals("click", tapSkip?.action?.type)
        assertNull(SolUniversalSkydiveEngine.matchInstantReflex("打开支付宝并付款"))
    }
}
