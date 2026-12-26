package ai.sol.next.i18n

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class SolI18nTest {

    @Test
    fun resolveStrictlyUsesPhoneLanguageAndIgnoresRegion() {
        // English phone language inside China -> MUST resolve to English, NEVER Chinese!
        assertEquals(SolLanguage.EN, SolLanguage.resolveFromLocale(Locale("en", "CN")))
        // Chinese phone language inside US -> MUST resolve to Simplified Chinese!
        assertEquals(SolLanguage.ZH_CN, SolLanguage.resolveFromLocale(Locale("zh", "US")))
        // Japanese phone language in Germany -> Japanese
        assertEquals(SolLanguage.JA, SolLanguage.resolveFromLocale(Locale("ja", "DE")))
        // Korean phone language in US -> Korean
        assertEquals(SolLanguage.KO, SolLanguage.resolveFromLocale(Locale("ko", "US")))
        // Spanish in US -> Spanish (Spain), Spanish in Mexico -> Latin America (es-419)
        assertEquals(SolLanguage.ES, SolLanguage.resolveFromLocale(Locale("es", "US")))
        assertEquals(SolLanguage.ES_419, SolLanguage.resolveFromLocale(Locale("es", "MX")))
        // French in Canada -> French (Canada), French in France -> French (France)
        assertEquals(SolLanguage.FR_CA, SolLanguage.resolveFromLocale(Locale("fr", "CA")))
        assertEquals(SolLanguage.FR, SolLanguage.resolveFromLocale(Locale("fr", "FR")))
        // German in Switzerland -> German
        assertEquals(SolLanguage.DE, SolLanguage.resolveFromLocale(Locale("de", "CH")))
        // Portuguese in Brazil -> pt-BR, Portugal -> pt-PT
        assertEquals(SolLanguage.PT, SolLanguage.resolveFromLocale(Locale("pt", "BR")))
        assertEquals(SolLanguage.PT_PT, SolLanguage.resolveFromLocale(Locale("pt", "PT")))
        // Hinglish (hi-Latn) vs Hindi (hi-IN)
        assertEquals(SolLanguage.HI_LATN, SolLanguage.resolveFromLocale(Locale.forLanguageTag("hi-Latn")))
        assertEquals(SolLanguage.HI, SolLanguage.resolveFromLocale(Locale("hi", "IN")))
        // Russian in Kazakhstan -> Russian
        assertEquals(SolLanguage.RU, SolLanguage.resolveFromLocale(Locale("ru", "KZ")))
        // Arabic in Egypt -> Arabic with RTL!
        val ar = SolLanguage.resolveFromLocale(Locale("ar", "EG"))
        assertEquals(SolLanguage.AR, ar)
        assertTrue(ar!!.isRtl)
        // Legacy Java Indonesian code "in" & Hebrew code "iw"
        assertEquals(SolLanguage.ID, SolLanguage.resolveFromLocale(Locale("in", "US")))
        assertEquals(SolLanguage.HE, SolLanguage.resolveFromLocale(Locale("iw", "IL")))
    }

    @Test
    fun fromCodeOrNullHandlesAllBcp47RegionalScriptAndLegacyCodes() {
        // Direct round-trip for all 67 codes, BCP-47 tags, and Codex locale tags
        for (lang in SolLanguage.entries) {
            assertEquals("code round-trip failed for $lang", lang, SolLanguage.fromCodeOrNull(lang.code))
            assertEquals("bcp47 round-trip failed for $lang", lang, SolLanguage.fromCodeOrNull(lang.bcp47Tag))
            assertEquals("codex tag round-trip failed for $lang", lang, SolLanguage.fromCodeOrNull(lang.codexLocaleTag))
        }
        // Regional, script & Android legacy variants
        assertEquals(SolLanguage.ZH_HK, SolLanguage.fromCodeOrNull("zh-Hant-HK"))
        assertEquals(SolLanguage.ZH_TW, SolLanguage.fromCodeOrNull("zh_TW"))
        assertEquals(SolLanguage.ZH_CN, SolLanguage.fromCodeOrNull("zh-Hans-SG"))
        assertEquals(SolLanguage.ID, SolLanguage.fromCodeOrNull("in"))
        assertEquals(SolLanguage.ID, SolLanguage.fromCodeOrNull("in-ID"))
        assertEquals(SolLanguage.ID, SolLanguage.fromCodeOrNull("in_ID"))
        assertEquals(SolLanguage.HE, SolLanguage.fromCodeOrNull("iw"))
        assertEquals(SolLanguage.HE, SolLanguage.fromCodeOrNull("iw-IL"))
        assertEquals(SolLanguage.NB, SolLanguage.fromCodeOrNull("no"))
        assertEquals(SolLanguage.NB, SolLanguage.fromCodeOrNull("nn-NO"))
        assertEquals(SolLanguage.TL, SolLanguage.fromCodeOrNull("fil-PH"))
        assertEquals(SolLanguage.ES_419, SolLanguage.fromCodeOrNull("es-419"))
        assertEquals(SolLanguage.FR_CA, SolLanguage.fromCodeOrNull("fr-CA"))
        assertEquals(SolLanguage.PT_PT, SolLanguage.fromCodeOrNull("pt-PT"))
        assertEquals(SolLanguage.HI_LATN, SolLanguage.fromCodeOrNull("hi-Latn"))
        assertEquals(SolLanguage.IS, SolLanguage.fromCodeOrNull("is-IS"))
        assertEquals(SolLanguage.AR, SolLanguage.fromCodeOrNull("ar-EG"))
        assertEquals(SolLanguage.FA, SolLanguage.fromCodeOrNull("fa-IR"))
        assertEquals(SolLanguage.UR, SolLanguage.fromCodeOrNull("ur-PK"))
        assertEquals(null, SolLanguage.fromCodeOrNull("auto"))
        assertEquals(null, SolLanguage.fromCodeOrNull(""))
        assertEquals(null, SolLanguage.fromCodeOrNull(null))
    }

    @Test
    fun chineseDistinguishesHansAndHantScriptsCleanly() {
        val hans = Locale.forLanguageTag("zh-Hans")
        val hant = Locale.forLanguageTag("zh-Hant")
        val zhTw = Locale.forLanguageTag("zh-TW")
        val zhHk = Locale.forLanguageTag("zh-HK")
        val zhCn = Locale.forLanguageTag("zh-CN")
        assertEquals(SolLanguage.ZH_CN, SolLanguage.resolveFromLocale(hans))
        assertEquals(SolLanguage.ZH_TW, SolLanguage.resolveFromLocale(hant))
        assertEquals(SolLanguage.ZH_TW, SolLanguage.resolveFromLocale(zhTw))
        assertEquals(SolLanguage.ZH_HK, SolLanguage.resolveFromLocale(zhHk))
        assertEquals(SolLanguage.ZH_CN, SolLanguage.resolveFromLocale(zhCn))
    }

    @Test
    fun orderedLocaleListFallsBackToEnglishForUnlistedLanguage() {
        assertEquals(SolLanguage.EN, SolLanguage.resolveFromLocales(listOf(Locale("eo", "001"))))
        assertEquals(
            SolLanguage.FR,
            SolLanguage.resolveFromLocales(listOf(Locale("eo", "001"), Locale("fr", "FR"))),
        )
    }

    @Test
    fun allSixtySevenLanguagesHaveCompleteNonBlankStringsValidFormatsAndRtlParity() {
        assertEquals(67, SolLanguage.entries.size)
        val rtlLangs = setOf(SolLanguage.AR, SolLanguage.HE, SolLanguage.FA, SolLanguage.UR)
        val stringFields = SolStrings::class.java.declaredFields.filter { it.type == String::class.java }
        assertTrue("Expected >100 string fields in SolStrings", stringFields.size > 100)

        for (lang in SolLanguage.entries) {
            assertEquals("RTL flag mismatch for $lang", lang in rtlLangs, lang.isRtl)
            assertTrue("nativeName blank for $lang", lang.nativeName.isNotBlank())
            assertTrue("englishName blank for $lang", lang.englishName.isNotBlank())
            assertTrue("toLocale() empty for $lang", lang.toLocale().language.isNotBlank())
            assertTrue("toSpeechLocale() empty for $lang", lang.toSpeechLocale().language.isNotBlank())
            assertTrue("llmLanguageDirective blank for $lang", SolI18n.llmLanguageDirective(lang).isNotBlank())

            val s = SolI18n.stringsFor(lang)
            // Exhaustive reflection guard: every single string field across all 67 locales MUST be non-blank!
            for (field in stringFields) {
                field.isAccessible = true
                val value = field.get(s) as String
                assertTrue("Field ${field.name} is blank for $lang", value.isNotBlank())
            }
            assertTrue("quickStarters empty for $lang", s.quickStarters.isNotEmpty())
            assertTrue("quickStarters has blank item for $lang", s.quickStarters.all { it.isNotBlank() })

            // Format-specifier crash guard across all 67 languages (prevents runtime IllegalFormatException!)
            val currentToLatest = String.format(Locale.US, s.otaCurrentToLatest, "0.2.0", "0.3.0")
            assertTrue("otaCurrentToLatest missing versions for $lang: $currentToLatest", currentToLatest.contains("0.2.0") && currentToLatest.contains("0.3.0"))
            val avail = String.format(Locale.US, s.otaBannerAvailable, "0.3.0")
            assertTrue("otaBannerAvailable missing version for $lang: $avail", avail.contains("0.3.0"))
            val dl = String.format(Locale.US, s.otaBannerDownloading, "0.3.0", 75)
            assertTrue("otaBannerDownloading missing version/pct for $lang: $dl", dl.contains("0.3.0") && dl.contains("75"))
            val ready = String.format(Locale.US, s.otaBannerReady, "0.3.0")
            assertTrue("otaBannerReady missing version for $lang: $ready", ready.contains("0.3.0"))

            // RTL directional punctuation guard:
            // - Chevrons (U+203A '›' / U+2039 '‹') are Unicode Bidi_Mirrored=Yes, so RTL strings must store
            //   logical '›' (never pre-mirrored '‹') so Android/Compose BiDi mirrors it ONCE to visual '‹'.
            // - Arrows (U+2192 '→' / U+2190 '←') are Bidi_Mirrored=No, so RTL strings must use '←' (never '→').
            if (lang.isRtl) {
                assertFalse("RTL $lang taskRunningPill pre-mirrors chevron (double-mirrors in BiDi): ${s.taskRunningPill}", s.taskRunningPill.contains('‹'))
                assertFalse("RTL $lang taskReadyPill pre-mirrors chevron (double-mirrors in BiDi): ${s.taskReadyPill}", s.taskReadyPill.contains('‹'))
                assertFalse("RTL $lang onboardingSkipLater pre-mirrors chevron (double-mirrors in BiDi): ${s.onboardingSkipLater}", s.onboardingSkipLater.contains('‹'))
                assertFalse("RTL $lang otaCurrentToLatest leaks LTR arrow: ${s.otaCurrentToLatest}", s.otaCurrentToLatest.contains('→'))
            }

            // Global equality & UNICEF copy completeness guard across all 67 languages
            val gc = SolGlobalEqualityCopy.forLanguage(lang)
            assertTrue("equalityTitle blank for $lang", gc.equalityTitle.isNotBlank())
            assertTrue("unicefTitle blank for $lang", gc.unicefTitle.isNotBlank())
            assertTrue("grantTitle blank for $lang", gc.grantTitle.isNotBlank())
            assertTrue("starterChat empty for $lang", gc.starterChat.isNotEmpty())
            assertTrue("starterTask empty for $lang", gc.starterTask.isNotEmpty())
            assertTrue("greetingForHour blank for $lang", gc.greetingForHour(10).isNotBlank())
        }
    }

    @Test
    fun safeFormatNeverCrashesOnMalformedTemplate() {
        assertEquals("v0.2.0 -> v0.3.0", SolI18n.safeFormat("v%s -> v%s", "0.2.0", "0.3.0"))
        assertEquals("Broken %d% template", SolI18n.safeFormat("Broken %d% template", 50))
    }

    @Test
    fun everyNonEnglishLanguageHasNativeHomeLoginTasksSettingsAndOtaCopy() {
        val enCopy = SolGlobalEqualityCopy.forLanguage(SolLanguage.EN)
        val enStrings = SolI18n.stringsFor(SolLanguage.EN)

        for (lang in SolLanguage.entries) {
            assertTrue("Expected native equality copy for $lang", SolGlobalEqualityCopy.hasNativeEqualityCopy(lang))
            if (lang == SolLanguage.EN) continue

            val gc = SolGlobalEqualityCopy.forLanguage(lang)
            assertFalse("$lang homeGreetingMorning still English", gc.homeGreetingMorning == enCopy.homeGreetingMorning)
            assertFalse("$lang homeGreetingAfternoon still English", gc.homeGreetingAfternoon == enCopy.homeGreetingAfternoon)
            assertFalse("$lang homeGreetingEvening still English", gc.homeGreetingEvening == enCopy.homeGreetingEvening)
            assertFalse("$lang homeTitleTask still English", gc.homeTitleTask == enCopy.homeTitleTask)
            assertFalse("$lang composerHintChat still English", gc.composerHintChat == enCopy.composerHintChat)
            assertFalse("$lang composerHintTask still English", gc.composerHintTask == enCopy.composerHintTask)
            assertFalse("$lang loginWelcomeTitle still English", gc.loginWelcomeTitle == enCopy.loginWelcomeTitle)
            assertFalse("$lang equalityTitle still English", gc.equalityTitle == enCopy.equalityTitle)
            assertFalse("$lang starterChat still English", gc.starterChat == enCopy.starterChat)
            assertFalse("$lang starterTask still English", gc.starterTask == enCopy.starterTask)

            val s = SolI18n.stringsFor(lang)
            assertFalse("$lang tabSettings still English", s.tabSettings == enStrings.tabSettings)
            assertFalse("$lang tasksTitle still English", s.tasksTitle == enStrings.tasksTitle)
            assertFalse("$lang statusRunning still English", s.statusRunning == enStrings.statusRunning)
            assertFalse("$lang statusDone still English", s.statusDone == enStrings.statusDone)
            assertFalse("$lang sectionModel still English", s.sectionModel == enStrings.sectionModel)
            assertFalse("$lang sectionPrivacy still English", s.sectionPrivacy == enStrings.sectionPrivacy)
            assertFalse("$lang otaUpdateNow still English", s.otaUpdateNow == enStrings.otaUpdateNow)
            assertFalse("$lang otaBannerAvailable still English", s.otaBannerAvailable == enStrings.otaBannerAvailable)
            assertFalse("$lang quickStarters still English", s.quickStarters == enStrings.quickStarters)
        }
    }

    @Test
    fun allSixtySevenCodexLanguagesHaveOfflineUiPacksWithZeroChineseOrEnglishBleed() {
        val sampleKeys = listOf(
            "注意：无线调试配对后关闭 Wi-Fi 也可使用，无线调试一直保持连接状态。",
            "权限与设备",
            "模型设置",
            "全球社区",
            "加入交流群",
            "自动识别配对码",
            "独立虚拟屏",
            "重新连接",
        )
        val cjkRegex = Regex("[\\u4e00-\\u9fff]")
        val jaWireless = SolZeroBlindspotLocalizer.tr(
            SolLanguage.JA,
            "注意：无线调试配对后关闭 Wi-Fi 也可使用，无线调试一直保持连接状态。",
            "Note: After pairing Wireless debugging, it stays connected even if you turn off Wi-Fi.",
        )
        assertFalse("Japanese wireless note must not fall back to English: $jaWireless", jaWireless.startsWith("Note:"))
        assertFalse("Japanese wireless note must not stay Simplified Chinese: $jaWireless", jaWireless.contains("无线调试"))

        for (lang in SolLanguage.entries) {
            if (lang == SolLanguage.ZH_CN) continue
            val pack = SolCodexLocalePacks.loadedKeysFor(lang)
            assertTrue("Offline UI pack missing or too small for $lang (size=${pack.size})", pack.size >= 1000)
            val offWifi = ai.sol.next.bg.WirelessPairingGuide.Message.OFF_WIFI_NOTE.text(lang.codexLocaleTag)
            assertTrue("OFF_WIFI_NOTE blank for $lang", offWifi.isNotBlank())
            if (lang != SolLanguage.EN) {
                assertFalse(
                    "OFF_WIFI_NOTE fell back to English for $lang: $offWifi",
                    offWifi == "Note: After pairing Wireless debugging, it stays connected even if you turn off Wi-Fi.",
                )
            }
            if (lang !in setOf(SolLanguage.ZH_CN, SolLanguage.ZH_TW, SolLanguage.ZH_HK, SolLanguage.JA)) {
                assertFalse("OFF_WIFI_NOTE leaked CJK for $lang: $offWifi", cjkRegex.containsMatchIn(offWifi))
            }
            for (k in sampleKeys) {
                val trVal = SolZeroBlindspotLocalizer.tr(lang, k, "__EN_FALLBACK__")
                assertFalse("Key '$k' hit fallback for $lang", trVal == "__EN_FALLBACK__")
                if (lang !in setOf(SolLanguage.ZH_CN, SolLanguage.ZH_TW, SolLanguage.ZH_HK, SolLanguage.JA)) {
                    assertFalse("Key '$k' leaked CJK for $lang: $trVal", cjkRegex.containsMatchIn(trVal))
                }
            }
        }
    }

    @Test
    fun resolveEffectiveSystemCodexLocaleMatchesNativeUiWhenFirstLocaleUnsupported() {
        val mixed = listOf(Locale("eo", "001"), Locale("ja", "JP"))
        assertEquals(SolLanguage.JA, SolLanguage.resolveFromLocales(mixed))
        assertEquals("ja-JP", SolLanguage.resolveEffectiveSystemCodexLocale(mixed))
        val codexTags = SolLanguage.systemCodexLocaleTags(mixed)
        assertEquals("ja-JP", codexTags.first())
        assertTrue("Expected raw unsupported tag retained in ordered list: $codexTags", codexTags.contains("eo-001"))
        assertEquals(listOf("eo-001", "ja-JP"), SolLanguage.rawSystemLocaleTags(mixed))
        assertEquals("en-US", SolLanguage.resolveEffectiveSystemCodexLocale(listOf(Locale("eo", "001"))))
    }

    @Test
    fun bcp47NormalizationGivesExplicitScriptPrecedenceAndPreservesRegionAfterScript() {
        val vectors = listOf(
            "zh-Hans-HK" to SolLanguage.ZH_CN,
            "zh-Hans-TW" to SolLanguage.ZH_CN,
            "zh-Hant-HK" to SolLanguage.ZH_HK,
            "zh-Hant-MO" to SolLanguage.ZH_HK,
            "zh-Hant" to SolLanguage.ZH_TW,
            "zh-Hant-TW" to SolLanguage.ZH_TW,
            "pt-Latn-PT" to SolLanguage.PT_PT,
            "pt-CH" to SolLanguage.PT_PT,
            "fr-Latn-CA" to SolLanguage.FR_CA,
            "es-Latn-MX" to SolLanguage.ES_419,
        )
        for ((tag, expected) in vectors) {
            assertEquals("fromCodeOrNull failed for $tag", expected, SolLanguage.fromCodeOrNull(tag))
            assertEquals(
                "resolveFromLocale failed for $tag",
                expected,
                SolLanguage.resolveFromLocale(Locale.forLanguageTag(tag)),
            )
        }
    }

    @Test
    fun regionalPacksTakePrecedenceOverCollapsedParentPhrases() {
        assertEquals("Alterar palavra-passe", SolZeroBlindspotLocalizer.tr(SolLanguage.PT_PT, "修改密码"))
        assertEquals("切換帳戶", SolZeroBlindspotLocalizer.tr(SolLanguage.ZH_HK, "切换账号"))
    }

    @Test
    fun japaneseLocalizerAvoidsInheritedEnglishAndSimplifiedChineseFallbacks() {
        val unconfigured = SolZeroBlindspotLocalizer.tr(SolLanguage.JA, "未配置")
        assertFalse("JA 未配置 fell back to English: $unconfigured", unconfigured.contains("Not set", ignoreCase = true))
        assertFalse("JA 未配置 stayed Simplified Chinese: $unconfigured", unconfigured == "未配置")

        val encrypted = SolZeroBlindspotLocalizer.tr(SolLanguage.JA, "端侧加密")
        assertFalse("JA 端侧加密 fell back to English: $encrypted", encrypted.equals("Encrypted", ignoreCase = true))
        assertFalse("JA 端侧加密 stayed Simplified Chinese: $encrypted", encrypted == "端侧加密")

        val perms = SolZeroBlindspotLocalizer.tr(SolLanguage.JA, "权限与设备")
        assertEquals("権限とデバイス", perms)

        val models = SolZeroBlindspotLocalizer.tr(SolLanguage.JA, "模型设置")
        assertEquals("モデル設定", models)
    }

    @Test
    fun dynamicStatusesAvoidEnglishBleedInNonEnglishLocales() {
        val checkedLangs = listOf(SolLanguage.HE, SolLanguage.FA, SolLanguage.UR, SolLanguage.JA, SolLanguage.KO)
        for (lang in checkedLangs) {
            val running = SolZeroBlindspotLocalizer.tr(lang, "运行中 :5555")
            assertTrue("Running port missing :5555 for $lang: $running", running.contains(":5555"))
            assertFalse("Running port bled English for $lang: $running", running == "Running :5555")

            val updateBadge = SolZeroBlindspotLocalizer.tr(lang, "新版本 v0.3.8")
            assertTrue("Update badge missing 0.3.8 for $lang: $updateBadge", updateBadge.contains("0.3.8"))
            assertFalse("Update badge bled English for $lang: $updateBadge", updateBadge == "Update v0.3.8")

            val updateNow = SolZeroBlindspotLocalizer.tr(lang, "立即更新 v0.3.8")
            assertTrue("Update Now missing 0.3.8 for $lang: $updateNow", updateNow.contains("0.3.8"))
            assertFalse("Update Now bled English for $lang: $updateNow", updateNow == "Update Now v0.3.8")

            val readyBanner = SolZeroBlindspotLocalizer.tr(lang, "新版本 v0.3.8 已就绪 · 点击极速更新")
            assertTrue("Ready banner missing 0.3.8 for $lang: $readyBanner", readyBanner.contains("0.3.8"))
            assertFalse("Ready banner bled English for $lang: $readyBanner", readyBanner == "Version v0.3.8 ready · Tap to update")
        }
    }

    @Test
    fun globalEqualityCopyNeverAdvertisesStale36LanguageCount() {
        val staleMarkers = listOf("36", "۳۶", "৩۶", "٣٦")
        for (lang in SolLanguage.entries) {
            val gc = SolGlobalEqualityCopy.forLanguage(lang)
            for (marker in staleMarkers) {
                assertFalse("$lang languagePickerTitle contains stale '$marker': ${gc.languagePickerTitle}", gc.languagePickerTitle.contains(marker))
                assertFalse("$lang languageSearchHint contains stale '$marker': ${gc.languageSearchHint}", gc.languageSearchHint.contains(marker))
                assertFalse("$lang loginWelcomeSubtitle contains stale '$marker': ${gc.loginWelcomeSubtitle}", gc.loginWelcomeSubtitle.contains(marker))
            }
        }
    }
}
