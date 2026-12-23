/*
 * Copyright (c) 2026 Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.vision

import ai.sol.next.os.SolAdpfEngine
import ai.sol.next.skydive.SolSpatialScreenMap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.FloatBuffer

class Build1090OcrAndVisionTest {

    @Test
    fun paddleDictionarySupportsMetadataSidecarAndBundledPpOcrV6Vocabularies() {
        val fromMeta = PaddleOcrModelSupport.dictionary(
            customMetadata = mapOf("character" to "你\n好\nA"),
            sidecarText = "ignored",
        )
        assertEquals(listOf("", "你", "好", "A", " "), fromMeta)
        assertTrue(PaddleOcrModelSupport.dictionaryMatchesVocabulary(fromMeta!!, 5))
        assertFalse(PaddleOcrModelSupport.dictionaryMatchesVocabulary(fromMeta, 6))

        val fromSidecar = PaddleOcrModelSupport.dictionary(
            customMetadata = emptyMap(),
            sidecarText = "\uFEFF确\r\n认\nOK\n",
        )
        assertEquals(listOf("", "确", "认", "OK", " "), fromSidecar)

        // Verify real downloaded official PP-OCRv6 Tiny & Small sidecars match ONNX output vocab dimensions
        // AND preserve interior full-width space \u3000 without shifting subsequent character indices!
        val tinyDictFile = File("../build/ppocr6-tiny/ppocr_keys_v1.txt")
        if (tinyDictFile.isFile) {
            val tinyDict = PaddleOcrModelSupport.dictionary(emptyMap(), tinyDictFile.readText(Charsets.UTF_8))
            assertNotNull(tinyDict)
            assertTrue(
                "PP-OCRv6 Tiny vocab must equal 6906 (6904 chars + blank + space), got ${tinyDict!!.size}",
                PaddleOcrModelSupport.dictionaryMatchesVocabulary(tinyDict, 6906),
            )
            assertEquals("\u3000", tinyDict[617])
        }
        val smallDictFile = File("../build/ppocr6-small/ppocr_keys_v1.txt")
        if (smallDictFile.isFile) {
            val smallDict = PaddleOcrModelSupport.dictionary(emptyMap(), smallDictFile.readText(Charsets.UTF_8))
            assertNotNull(smallDict)
            assertTrue(
                "PP-OCRv6 Small vocab must equal 18710 (18708 chars + blank + space), got ${smallDict!!.size}",
                PaddleOcrModelSupport.dictionaryMatchesVocabulary(smallDict, 18710),
            )
            assertEquals("\u3000", smallDict[1749])
        }
        // Corrupted interior blank line must fail closed rather than silently shifting all following indices
        assertNull(PaddleOcrModelSupport.dictionary(emptyMap(), "A\n\nB\n"))
    }

    @Test
    fun paddleBatchPlanHandlesDynamicStaticAndFixedBatchExports() {
        // Dynamic batch (-1): groups by width bucket and caps at maxBatchRows
        val dynamicBatches = PaddleOcrModelSupport.batchPlan(
            widths = listOf(160, 320, 160, 160, 320),
            inputShape = longArrayOf(-1L, 3L, 48L, -1L),
            maxBatchRows = 2,
        )
        assertEquals(3, dynamicBatches.size)
        assertEquals(PaddleOcrModelSupport.Batch(160, listOf(0, 2), 2), dynamicBatches[0])
        assertEquals(PaddleOcrModelSupport.Batch(160, listOf(3), 1), dynamicBatches[1])
        assertEquals(PaddleOcrModelSupport.Batch(320, listOf(1, 4), 2), dynamicBatches[2])

        // Static batch=1: strictly serial rows
        val serial = PaddleOcrModelSupport.batchPlan(
            widths = listOf(160, 160),
            inputShape = longArrayOf(1L, 3L, 48L, 320L),
        )
        assertEquals(2, serial.size)
        assertTrue(serial.all { it.tensorRows == 1 && it.indices.size == 1 })

        // Fixed batch=4: pads tensorRows to 4 while preserving real indices
        val fixed = PaddleOcrModelSupport.batchPlan(
            widths = listOf(224, 224),
            inputShape = longArrayOf(4L, 3L, 48L, 224L),
        )
        assertEquals(1, fixed.size)
        assertEquals(listOf(0, 1), fixed[0].indices)
        assertEquals(4, fixed[0].tensorRows)
    }

    @Test
    fun paddleCtcGreedyDecodeMatchesBetweenFloatArrayAndFloatBuffer() {
        val dict = listOf("", "支", "付", " ") // vocab = 4
        // Steps: [1(支), 1(支 dup), 0(blank), 2(付), 3(space), 2(付)] -> "支付 付"
        val steps = 6
        val vocab = 4
        val arr = FloatArray(steps * vocab) { -5f }
        val chosen = intArrayOf(1, 1, 0, 2, 3, 2)
        for (s in chosen.indices) {
            arr[s * vocab + chosen[s]] = 10f
        }
        assertEquals("支付 付", PaddleOcrModelSupport.ctcGreedyDecode(arr, 0, steps, vocab, dict))
        assertEquals("支付 付", PaddleOcrModelSupport.ctcGreedyDecode(FloatBuffer.wrap(arr), 0, steps, vocab, dict))

        // Rejects vocabulary mismatch & out-of-bounds offset safely
        assertNull(PaddleOcrModelSupport.ctcGreedyDecode(arr, 0, steps, vocab + 1, dict))
        assertNull(PaddleOcrModelSupport.ctcGreedyDecode(FloatBuffer.wrap(arr), arr.size, steps, vocab, dict))
    }

    @Test
    fun paddleOcrTierPolicyRespectsThermalTierMultiDisplayBudgetAndRoiHighResolution() {
        // Neither model ready -> NONE
        assertEquals(
            SolVisionEngine.PaddleOcrTier.NONE,
            SolVisionEngine.selectPaddleOcrTier(
                mlKitBoxCount = 0,
                roiHighResolution = true,
                gameCanvasMode = true,
                fastRegion = false,
                thermalTier = SolAdpfEngine.ThermalTier.COOL,
                activeDisplays = 1,
                tinyReady = false,
                smallReady = false,
            ),
        )

        // COOL + ROI high-res + <=2 displays + Small ready -> SMALL
        assertEquals(
            SolVisionEngine.PaddleOcrTier.SMALL,
            SolVisionEngine.selectPaddleOcrTier(
                mlKitBoxCount = 10,
                roiHighResolution = true,
                gameCanvasMode = false,
                fastRegion = false,
                thermalTier = SolAdpfEngine.ThermalTier.COOL,
                activeDisplays = 2,
                tinyReady = true,
                smallReady = true,
            ),
        )

        // COOL + ROI high-res + 3 concurrent displays -> downgrades to TINY to protect multi-display budget
        assertEquals(
            SolVisionEngine.PaddleOcrTier.TINY,
            SolVisionEngine.selectPaddleOcrTier(
                mlKitBoxCount = 10,
                roiHighResolution = true,
                gameCanvasMode = false,
                fastRegion = false,
                thermalTier = SolAdpfEngine.ThermalTier.COOL,
                activeDisplays = 3,
                tinyReady = true,
                smallReady = true,
            ),
        )

        // WARM_EFFICIENCY + ROI high-res -> downgrades to TINY
        assertEquals(
            SolVisionEngine.PaddleOcrTier.TINY,
            SolVisionEngine.selectPaddleOcrTier(
                mlKitBoxCount = 4,
                roiHighResolution = true,
                gameCanvasMode = false,
                fastRegion = false,
                thermalTier = SolAdpfEngine.ThermalTier.WARM_EFFICIENCY,
                activeDisplays = 1,
                tinyReady = true,
                smallReady = true,
            ),
        )

        // SEVERE_THROTTLED: skips full-frame inference when ML Kit already found >=2 boxes, still runs TINY on ROI or empty/1-box frame
        assertEquals(
            SolVisionEngine.PaddleOcrTier.NONE,
            SolVisionEngine.selectPaddleOcrTier(
                mlKitBoxCount = 5,
                roiHighResolution = false,
                gameCanvasMode = true,
                fastRegion = false,
                thermalTier = SolAdpfEngine.ThermalTier.SEVERE_THROTTLED,
                activeDisplays = 1,
                tinyReady = true,
                smallReady = true,
            ),
        )
        assertEquals(
            SolVisionEngine.PaddleOcrTier.TINY,
            SolVisionEngine.selectPaddleOcrTier(
                mlKitBoxCount = 1,
                roiHighResolution = false,
                gameCanvasMode = false,
                fastRegion = false,
                thermalTier = SolAdpfEngine.ThermalTier.SEVERE_THROTTLED,
                activeDisplays = 1,
                tinyReady = true,
                smallReady = true,
            ),
        )
        assertEquals(
            SolVisionEngine.PaddleOcrTier.TINY,
            SolVisionEngine.selectPaddleOcrTier(
                mlKitBoxCount = 5,
                roiHighResolution = true,
                gameCanvasMode = false,
                fastRegion = false,
                thermalTier = SolAdpfEngine.ThermalTier.SEVERE_THROTTLED,
                activeDisplays = 1,
                tinyReady = true,
                smallReady = true,
            ),
        )

        // Fast incremental tile region skips Paddle; COOL and WARM_EFFICIENCY preserve full sparse/game TINY capability
        assertEquals(
            SolVisionEngine.PaddleOcrTier.NONE,
            SolVisionEngine.selectPaddleOcrTier(
                mlKitBoxCount = 0,
                roiHighResolution = false,
                gameCanvasMode = true,
                fastRegion = true,
                thermalTier = SolAdpfEngine.ThermalTier.COOL,
                activeDisplays = 1,
                tinyReady = true,
                smallReady = true,
            ),
        )
        assertEquals(
            SolVisionEngine.PaddleOcrTier.TINY,
            SolVisionEngine.selectPaddleOcrTier(
                mlKitBoxCount = 2,
                roiHighResolution = false,
                gameCanvasMode = false,
                fastRegion = false,
                thermalTier = SolAdpfEngine.ThermalTier.COOL,
                activeDisplays = 1,
                tinyReady = true,
                smallReady = false,
            ),
        )
        assertEquals(
            SolVisionEngine.PaddleOcrTier.TINY,
            SolVisionEngine.selectPaddleOcrTier(
                mlKitBoxCount = 2,
                roiHighResolution = false,
                gameCanvasMode = true,
                fastRegion = false,
                thermalTier = SolAdpfEngine.ThermalTier.WARM_EFFICIENCY,
                activeDisplays = 1,
                tinyReady = true,
                smallReady = true,
            ),
        )

        // Recovery heuristics
        assertTrue(SolVisionEngine.shouldRunOcrRecovery(boxCount = 2, highRecall = false))
        assertFalse(SolVisionEngine.shouldRunOcrRecovery(boxCount = 5, highRecall = false))
        assertTrue(SolVisionEngine.shouldRunOcrRecovery(boxCount = 5, highRecall = true))
        assertFalse(SolVisionEngine.shouldRunOcrRecovery(boxCount = 12, highRecall = true))
    }

    @Test
    fun denseSpatialScreenMapPreservesBottomActionButtonsAndHashesAllElements() {
        val baseElements = ArrayList<SolSpatialScreenMap.SpatialElement>()
        // Top navigation bar
        baseElements += SolSpatialScreenMap.SpatialElement(
            id = "1", text = "返回", role = "btn", cx = 60, cy = 60,
            left = 20, top = 30, right = 100, bottom = 90,
            clickable = true, editable = false, scrollable = false, checked = null, focused = false,
            source = SolSpatialScreenMap.Source.UI_TREE,
        )
        // 130 dense middle body items (far exceeding the 88-element prompt budget)
        for (i in 1..130) {
            val row = (i - 1) / 2
            val cy = 180 + (row * 10).coerceAtMost(640)
            val cx = if (i % 2 == 0) 260 else 720
            baseElements += SolSpatialScreenMap.SpatialElement(
                id = (i + 1).toString(),
                text = "商品列表描述条目$i",
                role = "text",
                cx = cx,
                cy = cy,
                left = cx - 120,
                top = cy - 12,
                right = cx + 120,
                bottom = cy + 12,
                clickable = false,
                editable = false,
                scrollable = false,
                checked = null,
                focused = false,
                source = SolSpatialScreenMap.Source.UI_TREE,
            )
        }
        // Bottom checkout button that used to be truncated when total items > 88
        baseElements += SolSpatialScreenMap.SpatialElement(
            id = "999", text = "提交订单", role = "btn", cx = 820, cy = 940,
            left = 680, top = 900, right = 960, bottom = 980,
            clickable = true, editable = false, scrollable = false, checked = null, focused = false,
            source = SolSpatialScreenMap.Source.UI_TREE,
        )

        val snap1 = SolSpatialScreenMap.buildSnapshot(
            packageName = "com.example.shop",
            screenWidth = 1080,
            screenHeight = 2400,
            elements = baseElements,
            hasWebView = false,
            keyboardVisible = false,
        )
        assertTrue("Top bar action must survive dense screen compaction", snap1.promptText.contains("返回"))
        assertTrue("Bottom bar action must survive dense screen compaction", snap1.promptText.contains("提交订单"))
        assertTrue("Bottom zone header must be emitted", snap1.promptText.contains("[BOTTOM_BAR]"))

        // Mutating an omitted body item beyond the 88-element prompt budget must STILL change layoutHash
        val mutatedElements = baseElements.map { el ->
            if (el.id == "125") el.copy(text = "商品列表描述条目125_已降价") else el
        }
        val snap2 = SolSpatialScreenMap.buildSnapshot(
            packageName = "com.example.shop",
            screenWidth = 1080,
            screenHeight = 2400,
            elements = mutatedElements,
            hasWebView = false,
            keyboardVisible = false,
        )
        assertNotEquals("layoutHash must reflect changes outside the compact 88-item prompt slice", snap1.layoutHash, snap2.layoutHash)
    }

    @Test
    fun fuseOcrBoxesSupportsDenseScreensAndDistinguishesActionButtonsFromPlainText() {
        val boxes = ArrayList<OcrBox>()
        // 130 OCR items (verifying old 110 cap is raised to 512)
        for (i in 1..128) {
            val row = (i - 1) / 4
            val col = (i - 1) % 4
            val left = 20 + col * 240
            val top = 160 + row * 20
            boxes += OcrBox(
                text = "这是一段普通商品说明文字条目编号$i",
                xNorm = left + 90,
                yNorm = top + 8,
                leftNorm = left,
                topNorm = top,
                rightNorm = left + 180,
                bottomNorm = top + 16,
            )
        }
        boxes += OcrBox(
            text = "确认支付",
            xNorm = 820,
            yNorm = 930,
            leftNorm = 700,
            topNorm = 900,
            rightNorm = 940,
            bottomNorm = 960,
        )
        boxes += OcrBox(
            text = "这是一段很长的正文段落不应该被错误标记为可点击按钮",
            xNorm = 500,
            yNorm = 450,
            leftNorm = 100,
            topNorm = 430,
            rightNorm = 900,
            bottomNorm = 470,
        )

        val fused = SolSpatialScreenMap.fuseOcrBoxes(emptyList(), boxes)
        assertTrue("Fusion must keep >110 OCR items (got ${fused.size})", fused.size >= 120)

        val payBtn = fused.first { it.text == "确认支付" }
        assertTrue(payBtn.clickable)
        assertEquals("btn", payBtn.role)

        val paragraph = fused.first { it.text.startsWith("这是一段很长的正文段落") }
        assertFalse(paragraph.clickable)
        assertEquals("visual", paragraph.role)
    }
}
