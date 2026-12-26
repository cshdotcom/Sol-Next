// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.auth

import ai.sol.next.canvas.orbit.selectableLoginCountryCodes
import ai.sol.next.i18n.SolGlobalEqualityCopy
import ai.sol.next.i18n.SolLanguage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SolLoginDialingCodeCoverageTest {
    @Test fun everyLocaleDefaultDialCodeAcrossAll67LanguagesIsSelectableInLoginPicker() {
        assertEquals(67, SolLanguage.entries.size)
        val selectable = selectableLoginCountryCodes()
        val authCodes = SolAccountAuthManager.COUNTRY_CODES
        assertEquals(authCodes, selectable)

        val selectableSet = selectable.map { it.first }.toSet()
        assertEquals("COUNTRY_CODES must not contain duplicate dial codes", selectable.size, selectableSet.size)

        for (lang in SolLanguage.entries) {
            val defaultDial = SolGlobalEqualityCopy.forLanguage(lang).defaultDialCode
            assertTrue("defaultDialCode blank for ${lang.code}", defaultDial.startsWith("+"))
            assertTrue(
                "Default dial code '$defaultDial' for ${lang.code} (${lang.englishName}) missing from selectable login country codes",
                defaultDial in selectableSet,
            )
        }
        // Explicitly verify previously missing codes including Portugal (+351)
        for (required in listOf("+351", "+47", "+45", "+358", "+420", "+421", "+36", "+40", "+30", "+972", "+98", "+92", "+880", "+251", "+252", "+359", "+387", "+372", "+385", "+374", "+354", "+995", "+370", "+371", "+389", "+976", "+95", "+386", "+355", "+381")) {
            assertTrue("Expected $required in selectable login country codes", required in selectableSet)
        }
    }

    @Test fun allSelectableCountryCodesRenderCleanLocalizedNamesAndParseInternationalNumbers() {
        for ((dialCode, _) in selectableLoginCountryCodes()) {
            for (lang in listOf(SolLanguage.EN, SolLanguage.JA, SolLanguage.PT_PT, SolLanguage.AR, SolLanguage.ZH_CN)) {
                val label = SolAccountAuthManager.localizedCountryName(dialCode, lang)
                assertTrue("Label blank for $dialCode in ${lang.code}", label.isNotBlank())
                assertTrue("Label fell back to raw dial code for $dialCode in ${lang.code}", label != dialCode)
                if (lang != SolLanguage.ZH_CN && lang != SolLanguage.JA) {
                    assertFalse(
                        "Non-Chinese locale ${lang.code} leaked Han characters in '$label' for $dialCode",
                        label.any { it in '\u4e00'..'\u9fff' },
                    )
                }
            }
        }
        val ptParsed = SolAccountAuthManager.parseIdentifier("+351912345678")
        assertNotNull(ptParsed)
        assertEquals("+351", ptParsed?.countryCode)
        assertEquals("912345678", ptParsed?.rawDigits)

        val rsParsed = SolAccountAuthManager.parseIdentifier("+381641234567")
        assertNotNull(rsParsed)
        assertEquals("+381", rsParsed?.countryCode)
    }
}
