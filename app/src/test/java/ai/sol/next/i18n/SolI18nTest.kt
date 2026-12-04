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
        // Spanish in US -> Spanish
        assertEquals(SolLanguage.ES, SolLanguage.resolveFromLocale(Locale("es", "US")))
        // French in Canada -> French
        assertEquals(SolLanguage.FR, SolLanguage.resolveFromLocale(Locale("fr", "CA")))
        // German in Switzerland -> German
        assertEquals(SolLanguage.DE, SolLanguage.resolveFromLocale(Locale("de", "CH")))
        // Portuguese in Brazil -> Portuguese
        assertEquals(SolLanguage.PT, SolLanguage.resolveFromLocale(Locale("pt", "BR")))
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
        // Direct round-trip for all 36 codes and BCP-47 tags
        for (lang in SolLanguage.entries) {
            assertEquals("code round-trip failed for $lang", lang, SolLanguage.fromCodeOrNull(lang.code))
            assertEquals("bcp47 round-trip failed for $lang", lang, SolLanguage.fromCodeOrNull(lang.bcp47Tag))
            assertEquals("speech tag round-trip failed for $lang", lang, SolLanguage.fromCodeOrNull(lang.speechLocaleTag))
        }
        // Regional, script & Android legacy variants
        assertEquals(SolLanguage.ZH_TW, SolLanguage.fromCodeOrNull("zh-Hant-HK"))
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
        assertEquals(SolLanguage.ES, SolLanguage.fromCodeOrNull("es-419"))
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
        assertEquals(SolLanguage.ZH_TW, SolLanguage.resolveFromLocale(zhHk))
        assertEquals(SolLanguage.ZH_CN, SolLanguage.resolveFromLocale(zhCn))
    }

    @Test
    fun orderedLocaleListFallsBackToEnglishForUnlistedLanguage() {
        assertEquals(SolLanguage.EN, SolLanguage.resolveFromLocales(listOf(Locale("is", "IS"))))
        assertEquals(
            SolLanguage.FR,
            SolLanguage.resolveFromLocales(listOf(Locale("is", "IS"), Locale("fr", "FR"))),
        )
    }

    @Test
    fun allThirtySixLanguagesHaveCompleteNonBlankStringsValidFormatsAndRtlParity() {
        assertEquals(36, SolLanguage.entries.size)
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
            // Exhaustive reflection guard: every single string field across all 36 locales MUST be non-blank!
            for (field in stringFields) {
                field.isAccessible = true
                val value = field.get(s) as String
                assertTrue("Field ${field.name} is blank for $lang", value.isNotBlank())
            }
            assertTrue("quickStarters empty for $lang", s.quickStarters.isNotEmpty())
            assertTrue("quickStarters has blank item for $lang", s.quickStarters.all { it.isNotBlank() })

            // Format-specifier crash guard across all 36 languages (prevents runtime IllegalFormatException!)
            val currentToLatest = String.format(Locale.US, s.otaCurrentToLatest, "0.2.0", "0.3.0")
            assertTrue("otaCurrentToLatest missing versions for $lang: $currentToLatest", currentToLatest.contains("0.2.0") && currentToLatest.contains("0.3.0"))
            val avail = String.format(Locale.US, s.otaBannerAvailable, "0.3.0")
            assertTrue("otaBannerAvailable missing version for $lang: $avail", avail.contains("0.3.0"))
            val dl = String.format(Locale.US, s.otaBannerDownloading, "0.3.0", 75)
            assertTrue("otaBannerDownloading missing version/pct for $lang: $dl", dl.contains("0.3.0") && dl.contains("75"))
            val ready = String.format(Locale.US, s.otaBannerReady, "0.3.0")
            assertTrue("otaBannerReady missing version for $lang: $ready", ready.contains("0.3.0"))

            // RTL directional punctuation guard: AR/HE/FA/UR must NOT leak LTR › or → arrows!
            if (lang.isRtl) {
                assertFalse("RTL $lang taskRunningPill leaks LTR chevron: ${s.taskRunningPill}", s.taskRunningPill.contains('›'))
                assertFalse("RTL $lang taskReadyPill leaks LTR chevron: ${s.taskReadyPill}", s.taskReadyPill.contains('›'))
                assertFalse("RTL $lang onboardingSkipLater leaks LTR chevron: ${s.onboardingSkipLater}", s.onboardingSkipLater.contains('›'))
                assertFalse("RTL $lang otaCurrentToLatest leaks LTR arrow: ${s.otaCurrentToLatest}", s.otaCurrentToLatest.contains('→'))
            }

            // Global equality & UNICEF copy completeness guard across all 36 languages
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
}
