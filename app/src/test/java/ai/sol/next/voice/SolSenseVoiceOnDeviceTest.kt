/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
 */

package ai.sol.next.voice

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.FloatBuffer
import java.nio.file.Files
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

class SolSenseVoiceOnDeviceTest {

    private fun buildTestVocab(): Array<String> {
        val vocab = Array(64) { "" }
        vocab[0] = "<blank>"
        vocab[1] = "<|zh|>"
        vocab[2] = "<|en|>"
        vocab[3] = "<|yue|>"
        vocab[4] = "<|ja|>"
        vocab[5] = "<|ko|>"
        vocab[6] = "<|HAPPY|>"
        vocab[7] = "<|SAD|>"
        vocab[8] = "<|ANGRY|>"
        vocab[9] = "<|NEUTRAL|>"
        vocab[10] = "<|Speech|>"
        vocab[11] = "<|Laughter|>"
        vocab[12] = "<|Crying|>"
        vocab[13] = "<|BGM|>"
        vocab[14] = "<|withitn|>"
        vocab[15] = "<|woitn|>"
        vocab[20] = "▁哈"
        vocab[21] = "，"
        vocab[22] = "今"
        vocab[23] = "天"
        vocab[24] = "好"
        vocab[25] = "开"
        vocab[26] = "心"
        vocab[27] = "！"
        vocab[30] = "▁g"
        vocab[31] = "o"
        vocab[32] = "d"
        vocab[33] = "▁morn"
        vocab[34] = "ing"
        vocab[35] = "▁so"
        vocab[36] = "▁next"
        vocab[40] = "唔"
        vocab[41] = "好"
        vocab[42] = "意"
        vocab[43] = "思"
        vocab[44] = "。"
        vocab[50] = "打"
        vocab[51] = "开"
        vocab[52] = "骚"
        vocab[53] = "耐"
        vocab[54] = "斯"
        vocab[55] = "特"
        return vocab
    }

    private fun rmsOf(samples: FloatArray): Float {
        if (samples.isEmpty()) return 0f
        var sumSq = 0.0
        for (v in samples) {
            sumSq += v.toDouble() * v.toDouble()
        }
        return sqrt(sumSq / samples.size).toFloat()
    }

    @Test
    fun ctcDecodeCollapsesBlanksDedupsConsecutiveAndDecodesSentencePiece() {
        val vocab = buildTestVocab()

        // [g, g, o, o, BLANK, o, d, d, BLANK, morn, ing, ing] -> "good morning"
        val enIds = intArrayOf(
            2, 2, 0, 9, 10, 14,
            30, 30, 31, 31, 0, 31, 32, 32, 0, 33, 34, 34, 0,
        )
        val enResult = SolSenseVoiceOnDeviceEngine.decodeTokenIds(
            tokenIds = enIds,
            vocab = vocab,
            inferMs = 45L,
            audioDurationMs = 900L,
        )
        assertEquals("good morning", enResult.rawText)
        assertEquals("good morning", enResult.text)
        assertEquals("en", enResult.language)
        assertEquals("NEUTRAL", enResult.emotion)
        assertEquals("Speech", enResult.audioEvent)
        assertEquals(45L, enResult.inferMs)
        assertEquals(900L, enResult.audioDurationMs)
        assertEquals(0.05f, enResult.rtf, 0.001f)

        // Blank-separated repeated CJK token [▁哈, ▁哈, 0, ▁哈] -> "哈哈" (not "哈" or "哈哈哈")
        val zhIds = intArrayOf(
            1, 6, 11, 14,
            20, 20, 0, 20, 21, 22, 22, 23, 0, 24, 25, 26, 27,
        )
        val zhResult = SolSenseVoiceOnDeviceEngine.decodeTokenIds(
            tokenIds = zhIds,
            vocab = vocab,
        )
        assertEquals("哈哈，今天好开心！", zhResult.rawText)
        assertEquals("哈哈，今天好开心！", zhResult.text)
        assertEquals("zh", zhResult.language)
        assertEquals("HAPPY", zhResult.emotion)
        assertEquals("Laughter", zhResult.audioEvent)
    }

    @Test
    fun multimodalEmotionLanguageAndEventExtractionAcrossZhYueEn() {
        val vocab = buildTestVocab()

        // Cantonese + SAD + Crying
        val yueIds = intArrayOf(3, 7, 12, 14, 40, 41, 42, 43, 44)
        val yueResult = SolSenseVoiceOnDeviceEngine.decodeTokenIds(yueIds, vocab)
        assertEquals("yue", yueResult.language)
        assertEquals("SAD", yueResult.emotion)
        assertEquals("Crying", yueResult.audioEvent)
        assertEquals("唔好意思。", yueResult.text)

        // English + ANGRY + Speech + built-in hotword ("so next" -> "Sol Next")
        val enAngryIds = intArrayOf(2, 8, 10, 15, 35, 0, 36)
        val enAngryResult = SolSenseVoiceOnDeviceEngine.decodeTokenIds(enAngryIds, vocab)
        assertEquals("en", enAngryResult.language)
        assertEquals("ANGRY", enAngryResult.emotion)
        assertEquals("Speech", enAngryResult.audioEvent)
        assertEquals("so next", enAngryResult.rawText)
        assertEquals("Sol Next", enAngryResult.text)

        // Chinese + HAPPY + Laughter + built-in hotword ("打开骚耐斯特" -> "打开 Sol Next")
        val zhHotwordIds = intArrayOf(1, 6, 11, 14, 50, 51, 52, 53, 54, 55)
        val zhHotwordResult = SolSenseVoiceOnDeviceEngine.decodeTokenIds(zhHotwordIds, vocab)
        assertEquals("zh", zhHotwordResult.language)
        assertEquals("HAPPY", zhHotwordResult.emotion)
        assertEquals("Laughter", zhHotwordResult.audioEvent)
        assertEquals("打开骚耐斯特", zhHotwordResult.rawText)
        assertEquals("打开 Sol Next", zhHotwordResult.text)

        // Language ID mapping
        assertEquals(SolSenseVoiceOnDeviceEngine.LANG_AUTO, SolSenseVoiceOnDeviceEngine.languageIdForCode("auto"))
        assertEquals(SolSenseVoiceOnDeviceEngine.LANG_ZH, SolSenseVoiceOnDeviceEngine.languageIdForCode("zh-CN"))
        assertEquals(SolSenseVoiceOnDeviceEngine.LANG_EN, SolSenseVoiceOnDeviceEngine.languageIdForCode("en-US"))
        assertEquals(SolSenseVoiceOnDeviceEngine.LANG_YUE, SolSenseVoiceOnDeviceEngine.languageIdForCode("yue"))
        assertEquals(SolSenseVoiceOnDeviceEngine.LANG_JA, SolSenseVoiceOnDeviceEngine.languageIdForCode("ja"))
        assertEquals(SolSenseVoiceOnDeviceEngine.LANG_KO, SolSenseVoiceOnDeviceEngine.languageIdForCode("ko"))
    }

    @Test
    fun flatFloatBufferArgmaxAndMetadataParsersWorkZeroGc() {
        // 3 timesteps x 5 vocab logits
        val flat = floatArrayOf(
            -3.0f, 5.2f, 1.0f, -1.0f, 0.2f, // argmax = 1
            0.1f, -0.2f, -1.0f, 9.8f, 4.4f, // argmax = 3
            -9.0f, -5.0f, -2.5f, -8.0f, -4.0f, // argmax = 2 (all negative logits)
        )
        val ids = SolSenseVoiceOnDeviceEngine.argmaxLogitsFlat(
            buffer = FloatBuffer.wrap(flat),
            timeSteps = 3,
            vocabSize = 5,
        )
        assertArrayEquals(intArrayOf(1, 3, 2), ids)

        // Token table parser
        val tokensTxt = """
            <blank> 0
            <|zh|> 1
            ▁Hello 42
            世界 100
        """.trimIndent()
        val table = SolSenseVoiceOnDeviceEngine.parseTokensTable(tokensTxt, minSize = 128)
        assertEquals("<blank>", table[0])
        assertEquals("<|zh|>", table[1])
        assertEquals("▁Hello", table[42])
        assertEquals("世界", table[100])

        // CMVN 560-dim parser
        val validCmvnStr = (0 until 560).joinToString(",") { i -> String.format(Locale.US, "%.4f", i * 0.001f) }
        val parsed = SolSenseVoiceOnDeviceEngine.parseCmvnVector(validCmvnStr, 560)
        assertNotNull(parsed)
        assertEquals(560, parsed!!.size)
        assertEquals(0.0f, parsed[0], 1e-5f)
        assertEquals(0.559f, parsed[559], 1e-4f)
        assertNull(SolSenseVoiceOnDeviceEngine.parseCmvnVector("1.0,2.0,3.0", 560))
    }

    @Test
    fun hotwordCorrectorFixesBuiltInDomainDictionaryAndCustomFuzzyHotwords() {
        // Built-in Sol Next high-frequency domain dictionary
        assertEquals("打开 Sol Next", SolAsrHotwordCorrector.correct("打开骚耐斯特"))
        assertEquals("欢迎使用 Sol Next", SolAsrHotwordCorrector.correct("欢迎使用索尔耐斯特"))
        assertEquals("Sol Next", SolAsrHotwordCorrector.correct("首耐特"))
        assertEquals("Sol Next 真好用", SolAsrHotwordCorrector.correct("so next真好用"))
        assertEquals("灵狐朔和云豚悠", SolAsrHotwordCorrector.correct("灵胡说和云屯优"))
        assertEquals("灵狐朔与云豚悠", SolAsrHotwordCorrector.correct("灵狐说与云豚油"))
        assertEquals("用 DeepSeek 写代码", SolAsrHotwordCorrector.correct("用迪普西克写代码"))
        assertEquals("DeepSeek 模型", SolAsrHotwordCorrector.correct("地铺西克模型"))
        assertEquals("打开 WPS 文档", SolAsrHotwordCorrector.correct("打开维普斯文档"))
        assertEquals("提交到 GitHub", SolAsrHotwordCorrector.correct("提交到吉特哈布"))
        assertEquals("调用 OpenAI 接口", SolAsrHotwordCorrector.correct("调用欧鹏AI接口"))
        assertEquals("卡皮巴拉真可爱", SolAsrHotwordCorrector.correct("卡皮吧啦真可爱"))

        // Custom CJK colleague names & medical jargon via phonetic / edit-distance fuzzy matching
        val customHotwords = listOf(
            "林清宇",
            "李明轩",
            "阿莫西林",
            "Kubernetes",
            "Anthropic",
            "迈瑞医疗=卖瑞医疗,麦锐医疗",
        )
        assertEquals(
            "帮我给林清宇发消息",
            SolAsrHotwordCorrector.correct("帮我给林清雨发消息", customHotwords),
        )
        assertEquals(
            "通知李明轩下午开会",
            SolAsrHotwordCorrector.correct("通知李鸣宣下午开会", customHotwords),
        )
        assertEquals(
            "请按时服用阿莫西林",
            SolAsrHotwordCorrector.correct("请按时服用阿莫西琳", customHotwords),
        )
        assertEquals(
            "把服务部署到 Kubernetes 集群",
            SolAsrHotwordCorrector.correct("把服务部署到 kubernetis 集群", customHotwords),
        )
        assertEquals(
            "Anthropic 发布新模型",
            SolAsrHotwordCorrector.correct("Antropic发布新模型", customHotwords),
        )
        assertEquals(
            "查询迈瑞医疗最新股价",
            SolAsrHotwordCorrector.correct("查询卖瑞医疗最新股价", customHotwords),
        )

        // Normal everyday speech must NOT suffer false-positive corruption
        assertEquals(
            "今天天气真好，我们下午去公园散步吧。",
            SolAsrHotwordCorrector.correct("今天天气真好，我们下午去公园散步吧。", customHotwords),
        )

        // Punctuation & spacing polish
        assertEquals(
            "你好，世界！",
            SolAsrHotwordCorrector.normalizeCjkEnglishSpacing("，， 你 好 ， 世 界 ！"),
        )
    }

    @Test
    fun conditionPcmForAsrRemovesDcBoostsQuietSpeechAndEnforcesPeakSafety() {
        val sr = SolSenseVoiceOnDeviceEngine.SAMPLE_RATE
        val sampleCount = sr // 1.0 second @ 16 kHz

        // 1. DC offset removal + speech preservation: DC=0.45 + 600 Hz speech sine amp=0.08
        val dcPlusSpeech = FloatArray(sampleCount) { i ->
            0.45f + (0.08 * sin(2.0 * PI * 600.0 * i / sr)).toFloat()
        }
        val condDc = SolSenseVoiceOnDeviceEngine.conditionPcmForAsr(dcPlusSpeech, sampleRate = sr)
        val meanAfterHp = condDc.average().toFloat()
        assertTrue("Expected DC offset removed (|mean| < 0.01), got $meanAfterHp", abs(meanAfterHp) < 0.01f)
        assertTrue("Expected speech energy preserved", rmsOf(condDc) > 0.08f)

        // 2. Quiet far-field whisper AGC gain boost (amp=0.015 -> RMS ~0.0106 -> boosted toward -18 dBFS ~0.126)
        val quietSpeech = FloatArray(sampleCount) { i ->
            (0.015 * sin(2.0 * PI * 500.0 * i / sr)).toFloat()
        }
        val inRms = rmsOf(quietSpeech)
        val condQuiet = SolSenseVoiceOnDeviceEngine.conditionPcmForAsr(quietSpeech, sampleRate = sr)
        val outRms = rmsOf(condQuiet)
        assertTrue(
            "Expected AGC boost for quiet speech (inRms=$inRms, outRms=$outRms)",
            outRms > inRms * 5.0f && outRms <= inRms * 8.2f,
        )

        // 3. Pure digital silence stays silent (no quantization floor amplification)
        val silence = FloatArray(sampleCount) { 0f }
        val condSilence = SolSenseVoiceOnDeviceEngine.conditionPcmForAsr(silence, sampleRate = sr)
        assertEquals(0f, condSilence.maxOf { abs(it) }, 1e-6f)

        // 4. Extreme loud/clipping spikes + non-finite values capped cleanly by soft tanh safety ceiling <= 1.0f
        val extreme = FloatArray(sampleCount) { i ->
            when {
                i == 10 -> Float.NaN
                i == 20 -> Float.POSITIVE_INFINITY
                i % 500 == 0 -> 12.0f
                i % 500 == 250 -> -12.0f
                else -> (3.5 * sin(2.0 * PI * 700.0 * i / sr)).toFloat()
            }
        }
        val condExtreme = SolSenseVoiceOnDeviceEngine.conditionPcmForAsr(extreme, sampleRate = sr)
        var maxAbs = 0f
        for (v in condExtreme) {
            assertTrue("Expected finite output sample, got $v", v.isFinite())
            val a = abs(v)
            if (a > maxAbs) maxAbs = a
        }
        assertTrue("Expected peak safety <= 1.0f, got $maxAbs", maxAbs <= 1.0f)
        assertTrue("Expected strong active output after limiting, got $maxAbs", maxAbs > 0.2f)
    }

    @Test
    fun exactModelManifestSha256ByteLengthsAndGraphConstantsMatchVerifiedOnnx() {
        assertEquals("model.int8.onnx", SolSenseVoiceModelManager.MODEL_FILE_NAME)
        assertEquals(239_233_841L, SolSenseVoiceModelManager.MODEL_EXPECTED_BYTES)
        assertEquals(
            "c71f0ce00bec95b07744e116345e33d8cbbe08cef896382cf907bf4b51a2cd51",
            SolSenseVoiceModelManager.MODEL_EXPECTED_SHA256,
        )

        assertEquals("tokens.txt", SolSenseVoiceModelManager.TOKENS_FILE_NAME)
        assertEquals(315_894L, SolSenseVoiceModelManager.TOKENS_EXPECTED_BYTES)
        assertEquals(
            "f449eb28dc567533d7fa59be34e2abca8784f771850c78a47fb731a31429a1dc",
            SolSenseVoiceModelManager.TOKENS_EXPECTED_SHA256,
        )

        assertEquals(
            "https://webui.67-230-181-51.sslip.io/assets/sol-updates/models/sensevoice-small-int8/",
            SolSenseVoiceModelManager.PRIMARY_CDN_BASE,
        )
        assertEquals(
            "https://hf-mirror.com/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/resolve/main/",
            SolSenseVoiceModelManager.FALLBACK_MIRROR_BASE,
        )

        // Verified ONNX tensor & metadata identifiers
        assertEquals("x", SolSenseVoiceOnDeviceEngine.INPUT_X)
        assertEquals("x_length", SolSenseVoiceOnDeviceEngine.INPUT_X_LENGTH)
        assertEquals("language", SolSenseVoiceOnDeviceEngine.INPUT_LANGUAGE)
        assertEquals("text_norm", SolSenseVoiceOnDeviceEngine.INPUT_TEXT_NORM)
        assertEquals("logits", SolSenseVoiceOnDeviceEngine.OUTPUT_LOGITS)
        assertEquals("neg_mean", SolSenseVoiceOnDeviceEngine.META_NEG_MEAN)
        assertEquals("inv_stddev", SolSenseVoiceOnDeviceEngine.META_INV_STDDEV)
        assertEquals(560, SolSenseVoiceOnDeviceEngine.LFR_DIM)
        assertEquals(25_055, SolSenseVoiceOnDeviceEngine.VOCAB_SIZE)
        assertEquals(14, SolSenseVoiceOnDeviceEngine.TEXT_NORM_WITH_ITN)
        assertEquals(15, SolSenseVoiceOnDeviceEngine.TEXT_NORM_WITHOUT_ITN)
    }

    @Test
    fun resumableDownloaderSupportsHttpRangeResumeMirrorFallbackAndSha256() {
        val tempDir = Files.createTempDirectory("sol-sensevoice-dl-test").toFile()
        val primaryServer = MockWebServer()
        val fallbackServer = MockWebServer()
        try {
            primaryServer.start()
            fallbackServer.start()

            val fullPayload = "SolNext-SenseVoice-Small-Pro-INT8-Chunk-".repeat(256).toByteArray(Charsets.UTF_8)
            val expectedSha = SolSenseVoiceModelManager.sha256Hex(fullPayload)
            val splitOffset = fullPayload.size / 2

            // Pre-seed half-downloaded .part file to verify HTTP Range resume
            val partFile = File(tempDir, "test_model.bin.part")
            partFile.writeBytes(fullPayload.copyOfRange(0, splitOffset))

            // Primary mirror fails with 503 -> must fail over to fallback mirror
            primaryServer.enqueue(MockResponse().setResponseCode(503))

            // Fallback mirror serves remaining bytes with 206 Partial Content
            val tailBytes = fullPayload.copyOfRange(splitOffset, fullPayload.size)
            fallbackServer.enqueue(
                MockResponse()
                    .setResponseCode(206)
                    .addHeader("Content-Range", "bytes $splitOffset-${fullPayload.size - 1}/${fullPayload.size}")
                    .setBody(Buffer().write(tailBytes)),
            )

            val statuses = mutableListOf<SenseVoiceModelStatus>()
            val spec = SenseVoiceArtifactSpec(
                fileName = "test_model.bin",
                expectedBytes = fullPayload.size.toLong(),
                expectedSha256 = expectedSha,
            )
            val mirrors = listOf(
                "Primary-Test-CDN" to primaryServer.url("/").toString(),
                "Fallback-Test-Mirror" to fallbackServer.url("/").toString(),
            )

            val ok = runBlocking {
                SolSenseVoiceModelManager.downloadArtifactsToDir(
                    targetDir = tempDir,
                    artifacts = listOf(spec),
                    mirrors = mirrors,
                    client = OkHttpClient(),
                    onStatus = { statuses.add(it) },
                )
            }

            assertTrue("Expected download with Range resume + mirror fallback to succeed", ok)
            val finalFile = File(tempDir, "test_model.bin")
            assertTrue("Expected final atomic-renamed file to exist", finalFile.isFile)
            assertFalse("Expected .part file to be atomically renamed away", partFile.exists())
            assertArrayEquals(fullPayload, finalFile.readBytes())

            val fallbackReq = fallbackServer.takeRequest()
            assertEquals("bytes=$splitOffset-", fallbackReq.getHeader("Range"))
            assertTrue(statuses.any { it is SenseVoiceModelStatus.DOWNLOADING && it.activeMirror == "Fallback-Test-Mirror" })
            assertTrue(statuses.any { it === SenseVoiceModelStatus.VERIFYING })
            assertEquals(SenseVoiceModelStatus.READY, statuses.last())
        } finally {
            runCatching { primaryServer.shutdown() }
            runCatching { fallbackServer.shutdown() }
            tempDir.deleteRecursively()
        }
    }
}
