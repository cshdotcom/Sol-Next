package ai.sol.next

import ai.sol.next.os.SolGkdAdSkipEngine
import ai.sol.next.os.SolOsAccessibilityService
import ai.sol.next.personal.SolNotificationVoiceReader
import ai.sol.next.voice.SolLocalNeuralTts
import ai.sol.next.voice.SolVoiceTts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SolV954UpgradeTest {

    @Test
    fun maleVoiceGenderClassifierNeverConfusesFemaleSubstringWithMale() {
        // Classic bug regression guard: `"zho-CHN-female".contains("male") == true`!
        assertEquals(SolVoiceTts.VoiceGender.FEMALE, SolVoiceTts.classifyVoiceGender("zho-CHN-female"))
        assertEquals(SolVoiceTts.VoiceGender.FEMALE, SolVoiceTts.classifyVoiceGender("zh-cn-smtf00-local"))
        assertEquals(SolVoiceTts.VoiceGender.FEMALE, SolVoiceTts.classifyVoiceGender("cmn-cn-x-ccc-local"))
        assertEquals(SolVoiceTts.VoiceGender.FEMALE, SolVoiceTts.classifyVoiceGender("cmn-cn-x-cce-local"))
        assertEquals(SolVoiceTts.VoiceGender.FEMALE, SolVoiceTts.classifyVoiceGender("zh-CN-XiaoxiaoNeural"))

        // True male voices across Google TTS, Samsung SMT, Microsoft/Azure, iFlytek & features
        assertEquals(SolVoiceTts.VoiceGender.MALE, SolVoiceTts.classifyVoiceGender("cmn-cn-x-ccd-local"))
        assertEquals(SolVoiceTts.VoiceGender.MALE, SolVoiceTts.classifyVoiceGender("cmn-cn-x-ssa-local"))
        assertEquals(SolVoiceTts.VoiceGender.MALE, SolVoiceTts.classifyVoiceGender("zh-cn-smtm00-local"))
        assertEquals(SolVoiceTts.VoiceGender.MALE, SolVoiceTts.classifyVoiceGender("zho-CHN-m00"))
        assertEquals(SolVoiceTts.VoiceGender.MALE, SolVoiceTts.classifyVoiceGender("zh-CN-YunxiNeural"))
        assertEquals(SolVoiceTts.VoiceGender.MALE, SolVoiceTts.classifyVoiceGender("custom-voice", setOf("gender=male")))
        assertEquals(SolVoiceTts.VoiceGender.FEMALE, SolVoiceTts.classifyVoiceGender("custom-voice", setOf("gender=female")))

        // Adaptive prosody: true male keeps natural 0.95f pitch; female-only ROM shifts cleanly to 0.65f baritone
        val (rateTrueMale, pitchTrueMale) = SolVoiceTts.resolvePresetProsody(SolLocalNeuralTts.SID_ZH_MALE_CALM, SolVoiceTts.VoiceGender.MALE)
        assertTrue(pitchTrueMale >= 0.90f && rateTrueMale <= 1.0f)
        val (rateFallback, pitchFallback) = SolVoiceTts.resolvePresetProsody(SolLocalNeuralTts.SID_ZH_MALE_CALM, SolVoiceTts.VoiceGender.FEMALE)
        assertTrue("Expected deep baritone pitch <= 0.70f for fallback, got $pitchFallback", pitchFallback <= 0.70f)
        assertTrue(rateFallback <= 0.96f)

        // Cloud TTS SID-aware male voice resolution
        assertEquals("onyx", SolVoiceTts.resolveCloudVoiceForSid("alloy", SolLocalNeuralTts.SID_ZH_MALE_CALM, "https://api.openai.com/v1"))
        assertEquals("zh_male_yunzhou_jupiter_bigtts", SolVoiceTts.resolveCloudVoiceForSid("zh_female_qingxin", SolLocalNeuralTts.SID_ZH_MALE_CALM, "https://ark.cn-beijing.volces.com/api/v3"))
        assertEquals("Ethan", SolVoiceTts.resolveCloudVoiceForSid("Cherry", SolLocalNeuralTts.SID_ZH_MALE_CALM, "https://dashscope.aliyuncs.com/compatible-mode/v1"))
    }

    @Test
    fun appCloneNotificationLabelFormatsClearlyWithoutDuplication() {
        assertEquals("微信", SolNotificationVoiceReader.formatAppLabelForProfile("微信", isCloneProfile = false))
        assertEquals("微信分身", SolNotificationVoiceReader.formatAppLabelForProfile("微信", isCloneProfile = true))
        assertEquals("微信分身", SolNotificationVoiceReader.formatAppLabelForProfile("微信分身", isCloneProfile = true))
        assertEquals("QQ分身", SolNotificationVoiceReader.formatAppLabelForProfile("QQ", isCloneProfile = true))
        assertEquals("分身应用", SolNotificationVoiceReader.formatAppLabelForProfile("", isCloneProfile = true))
    }

    @Test
    fun universalImePackageMatcherRecognizesDoubaoAndAllMajorImes() {
        val imes = listOf(
            "com.bytedance.ime",
            "com.bytedance.android.input",
            "com.doubao.inputmethod",
            "com.larus.ime",
            "com.tencent.wetype",
            "com.sohu.inputmethod.sogou",
            "com.baidu.input",
            "com.iflytek.inputmethod",
            "com.samsung.android.honeyboard",
            "com.google.android.inputmethod.latin",
            "org.fcitx.fcitx5.android",
            "com.osfans.trime",
        )
        imes.forEach { pkg ->
            assertTrue("Expected IME recognized: $pkg", SolOsAccessibilityService.isKnownSoftKeyboardPackage(pkg))
        }
        assertFalse(SolOsAccessibilityService.isKnownSoftKeyboardPackage("com.tencent.mm"))
        assertFalse(SolOsAccessibilityService.isKnownSoftKeyboardPackage("com.ss.android.ugc.aweme"))
        assertFalse(SolOsAccessibilityService.isKnownSoftKeyboardPackage("com.xingin.xhs"))
    }

    @Test
    fun gkdAdSkipSplashClassifierSelectorParserAndSubscriptionJsonWork() {
        // Splash skip text detection
        assertTrue(SolGkdAdSkipEngine.isLikelySplashSkipText("跳过"))
        assertTrue(SolGkdAdSkipEngine.isLikelySplashSkipText("跳过 3s"))
        assertTrue(SolGkdAdSkipEngine.isLikelySplashSkipText("5秒跳过"))
        assertTrue(SolGkdAdSkipEngine.isLikelySplashSkipText("跳过广告"))
        assertTrue(SolGkdAdSkipEngine.isLikelySplashSkipText("Skip Ad"))
        assertFalse(SolGkdAdSkipEngine.isLikelySplashSkipText("不要跳过这一段很长的新闻正文内容"))
        assertFalse(SolGkdAdSkipEngine.isLikelySplashSkipText("立即下载"))

        // Selector syntax parsing (including child combinator > and text.length)
        val sel = SolGkdAdSkipEngine.parseGkdSelector("""FrameLayout > TextView[text*="跳过"][text.length<=6][clickable=true]""")
        assertEquals("FrameLayout", sel.className)
        assertNotNull(sel.childSelector)
        assertEquals("TextView", sel.childSelector?.className)
        assertEquals("跳过", sel.childSelector?.textContains)
        assertEquals(6, sel.childSelector?.maxTextLength)
        assertTrue(sel.childSelector?.requireClickable == true)

        val vidSel = SolGkdAdSkipEngine.parseGkdSelector("""[vid="tt_splash_skip_btn"]""")
        assertEquals("tt_splash_skip_btn", vidSel.vid)

        // GKD subscription JSON parsing
        val sampleJson = """
            {
              "name": "测试订阅",
              "apps": [
                {
                  "id": "tv.danmaku.bili",
                  "groups": [
                    {
                      "name": "开屏广告",
                      "activityIds": [".MainActivityV2"],
                      "rules": [
                        { "matches": "[vid=\"count_down\"]", "actionCd": 1200, "actionMaximum": 2 }
                      ]
                    }
                  ]
                }
              ]
            }
        """.trimIndent()
        val (name, rules) = SolGkdAdSkipEngine.parseGkdSubscriptionJson(sampleJson)
        assertEquals("测试订阅", name)
        assertEquals(1, rules.size)
        assertEquals("tv.danmaku.bili", rules[0].appId)
        assertEquals("""[vid="count_down"]""", rules[0].selector)
        assertTrue(SolGkdAdSkipEngine.matchesActivityFilter("tv.danmaku.bili.MainActivityV2", rules[0].activityIds, rules[0].excludeActivityIds))
        assertFalse(SolGkdAdSkipEngine.matchesActivityFilter("tv.danmaku.bili.VideoDetailActivity", rules[0].activityIds, rules[0].excludeActivityIds))
    }
}
