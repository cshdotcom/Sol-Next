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
        // Legacy Java Indonesian code "in" -> ID
        assertEquals(SolLanguage.ID, SolLanguage.resolveFromLocale(Locale("in", "US")))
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
    fun allThirtySixLanguagesHaveCompleteNonBlankStrings() {
        assertEquals(36, SolLanguage.entries.size)
        val rtlLangs = setOf(SolLanguage.AR, SolLanguage.HE, SolLanguage.FA, SolLanguage.UR)
        for (lang in SolLanguage.entries) {
            val s = SolI18n.stringsFor(lang)
            assertTrue("heroTagline blank for $lang", s.heroTagline.isNotBlank())
            assertTrue("settingsTitle blank for $lang", s.settingsTitle.isNotBlank())
            assertTrue("otaWhatsNew blank for $lang", s.otaWhatsNew.isNotBlank())
            assertTrue("otaUpdateNow blank for $lang", s.otaUpdateNow.isNotBlank())
            assertTrue("languagePickerTitle blank for $lang", s.languagePickerTitle.isNotBlank())
            assertEquals(lang in rtlLangs, lang.isRtl)
        }
    }
}
