// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.auth.SolAccountAuthManager
import ai.sol.next.bg.SolMultiVirtualScreenPool.SlotView
import ai.sol.next.canvas.orbit.compactStatusLabel
import ai.sol.next.i18n.SolCodexLocalePacks
import ai.sol.next.i18n.SolLanguage
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MobileVoiceRulesLocaleTest {
    private val advertisedCommandsKey = "支持口令：「暂停」「继续执行」「汇报进度」「看看屏幕」「停止任务」，也可随时口头补充要求。"

    @Suppress("UNCHECKED_CAST")
    private fun loadedUiPackCount(): Int {
        val field = SolCodexLocalePacks::class.java.getDeclaredField("cache")
        field.isAccessible = true
        return (field.get(SolCodexLocalePacks) as ConcurrentHashMap<*, *>).size
    }

    private fun extractAdvertisedFiveCommands(lang: SolLanguage, rawHint: String): List<String> {
        if (lang == SolLanguage.PA) {
            val punjabi = Regex("'([^']+?(?:'ਤੇ[^']*)?)'").findAll(rawHint).map { it.groupValues[1].trim() }.toList()
            if (punjabi.size == 5) return punjabi
        }
        val patterns = listOf(
            Regex("「([^」]+)」"),
            Regex("«([^»]+)»"),
            Regex("„([^“”\"]+)[“”\"]"),
            Regex("“([^”]+)”"),
            Regex("\"([^\"]+)\""),
            Regex("(?<![\\p{L}])'([^']+)'(?![\\p{L}])"),
        )
        for (rx in patterns) {
            val found = rx.findAll(rawHint).map { it.groupValues[1].trim() }.toList()
            if (found.size == 5) return found
        }
        error("Expected 5 quoted commands for ${lang.code}, got none from: $rawHint")
    }

    @Test fun voiceRecognitionUsesCompactIndexWithoutLoadingFullUiDictionaries() {
        val before = loadedUiPackCount()
        assertEquals(67, SolLanguage.entries.size)
        for (lang in SolLanguage.entries) {
            val endPhrase = MobileVoiceRules.endVoicePhrase(lang)
            assertTrue("endVoicePhrase blank for ${lang.code}", endPhrase.isNotBlank())
            assertTrue(MobileVoiceRules.isEndVoiceCommand(endPhrase, lang))
            assertEquals(MobileUtterance.END, MobileVoiceRules.classifyTaskCommand(endPhrase, lang))
            for (cmd in listOf(
                MobileUtterance.STOP,
                MobileUtterance.PAUSE,
                MobileUtterance.RESUME,
                MobileUtterance.PROGRESS,
                MobileUtterance.LOOK,
                MobileUtterance.END,
            )) {
                val phrases = MobileVoiceRules.commandPhrases(lang, cmd)
                assertTrue("Missing $cmd phrases for ${lang.code}", phrases.isNotEmpty())
                for (phrase in phrases) {
                    assertEquals(
                        "${lang.code} $cmd phrase '$phrase' must classify as $cmd",
                        cmd,
                        MobileVoiceRules.classifyTaskCommand(phrase, lang),
                    )
                    assertEquals(
                        "${lang.code} $cmd phrase '$phrase' must parse as $cmd",
                        cmd,
                        MobileVoiceRules.parse(phrase, lang),
                    )
                    assertEquals(
                        "${lang.code} $cmd phrase '$phrase' must parse globally as $cmd",
                        cmd,
                        MobileVoiceRules.parse(phrase),
                    )
                }
            }
        }
        val after = loadedUiPackCount()
        assertEquals(
            "Voice command recognition and endVoicePhrase lookup across all 67 locales must load ZERO ui_*.json packs",
            before,
            after,
        )
    }

    @Test fun everyAdvertisedPhraseForAll6CommandsAcrossAll67LanguagesParsesToExpectedCommand() {
        assertEquals(67, SolLanguage.entries.size)
        val expectedOrder = listOf(
            MobileUtterance.PAUSE,
            MobileUtterance.RESUME,
            MobileUtterance.PROGRESS,
            MobileUtterance.LOOK,
            MobileUtterance.STOP,
        )
        for (lang in SolLanguage.entries) {
            val (hintText, advertisedEnd) = if (lang == SolLanguage.ZH_CN) {
                advertisedCommandsKey to "结束语音"
            } else {
                val raw = requireNotNull(
                    MobileVoiceRulesLocaleTest::class.java.classLoader
                        ?.getResourceAsStream("sol_i18n/ui_${lang.resourceKey()}.json")
                        ?.bufferedReader(Charsets.UTF_8)
                        ?.use { it.readText() },
                ) { "Missing ui_${lang.resourceKey()}.json" }
                val json = JSONObject(raw)
                json.getString(advertisedCommandsKey) to json.getString("结束语音").trim()
            }
            val advertisedFive = extractAdvertisedFiveCommands(lang, hintText)
            assertEquals("Expected 5 advertised commands for ${lang.code}", 5, advertisedFive.size)
            for ((idx, expectedCmd) in expectedOrder.withIndex()) {
                val phrase = advertisedFive[idx]
                assertEquals(
                    "Advertised $expectedCmd phrase '$phrase' for ${lang.code} must parse to $expectedCmd",
                    expectedCmd,
                    MobileVoiceRules.parse(phrase, lang),
                )
                assertEquals(
                    "Advertised $expectedCmd phrase '$phrase' (${lang.code}) must parse globally to $expectedCmd",
                    expectedCmd,
                    MobileVoiceRules.parse(phrase),
                )
                assertEquals(
                    "Punctuated $expectedCmd phrase '$phrase.' (${lang.code}) must parse to $expectedCmd",
                    expectedCmd,
                    MobileVoiceRules.parse("$phrase.", lang),
                )
            }

            assertEquals("endVoicePhrase(${lang.code}) must match ui pack", advertisedEnd, MobileVoiceRules.endVoicePhrase(lang))
            assertTrue("isEndVoiceCommand(${lang.code}) must accept '$advertisedEnd'", MobileVoiceRules.isEndVoiceCommand(advertisedEnd, lang))
            assertEquals(MobileUtterance.END, MobileVoiceRules.parse(advertisedEnd, lang))
            assertEquals(MobileUtterance.END, MobileVoiceRules.parse(advertisedEnd))
            assertEquals(MobileUtterance.END, MobileVoiceRules.parse("「$advertisedEnd」。", lang))

            for (offline in listOf(false, true)) {
                val hint = MobileVoiceRules.endVoicePromptHint(lang, offlineSenseVoice = offline)
                assertTrue("${lang.code} prompt (offline=$offline) must advertise exact phrase '$advertisedEnd', got: $hint", advertisedEnd in hint)
            }
        }
    }

    @Test fun knownAuditTerminationAndTaskCommandPhrasesNeverSteerOrSend() {
        val samples = listOf(
            Triple(SolLanguage.JA, "音声を終了", MobileUtterance.END),
            Triple(SolLanguage.JA, "タスクを停止", MobileUtterance.STOP),
            Triple(SolLanguage.JA, "一時停止", MobileUtterance.PAUSE),
            Triple(SolLanguage.JA, "再開", MobileUtterance.RESUME),
            Triple(SolLanguage.JA, "進捗を報告", MobileUtterance.PROGRESS),
            Triple(SolLanguage.JA, "画面を見て", MobileUtterance.LOOK),
            Triple(SolLanguage.ES, "Detener tarea", MobileUtterance.STOP),
            Triple(SolLanguage.ES, "¿Qué ves?", MobileUtterance.LOOK),
            Triple(SolLanguage.FR, "Fin de la voix", MobileUtterance.END),
            Triple(SolLanguage.FR, "Terminer la voix", MobileUtterance.END),
            Triple(SolLanguage.FR, "Décris l'écran", MobileUtterance.LOOK),
            Triple(SolLanguage.KO, "음성 종료", MobileUtterance.END),
            Triple(SolLanguage.KO, "작업 중지", MobileUtterance.STOP),
            Triple(SolLanguage.DE, "Sprache beenden", MobileUtterance.END),
            Triple(SolLanguage.DE, "Aufgabe stoppen", MobileUtterance.STOP),
            Triple(SolLanguage.RU, "Конец голоса", MobileUtterance.END),
            Triple(SolLanguage.RU, "Завершить голос", MobileUtterance.END),
            Triple(SolLanguage.RU, "Остановить задачу", MobileUtterance.STOP),
            Triple(SolLanguage.PA, "ਸਕ੍ਰੀਨ 'ਤੇ ਕੀ ਹੈ", MobileUtterance.LOOK),
            Triple(SolLanguage.AR, "التقدم", MobileUtterance.PROGRESS),
            Triple(SolLanguage.ZH_TW, "結束語音", MobileUtterance.END),
            Triple(SolLanguage.ZH_HK, "結束語音", MobileUtterance.END),
            Triple(SolLanguage.EN, "End voice", MobileUtterance.END),
            Triple(SolLanguage.EN, "Stop voice", MobileUtterance.END),
            Triple(SolLanguage.ZH_CN, "结束语音", MobileUtterance.END),
        )
        for ((lang, phrase, expected) in samples) {
            assertEquals("$phrase (${lang.code}) must resolve to $expected", expected, MobileVoiceRules.parse(phrase, lang))
            assertEquals("$phrase without explicit lang must resolve to $expected", expected, MobileVoiceRules.parse(phrase))
        }
    }

    @Test fun virtualScreenCompactStatusLabelsNeverTruncateEnglishWords() {
        val base = SlotView("s1", 1, "T", "task", "pkg", 10, "shell_vd", "idle", false, "", previewEpoch = 1)
        assertEquals("Done", base.copy(status = "done").compactStatusLabel(SolLanguage.EN))
        assertEquals("Stop", base.copy(status = "cancelled").compactStatusLabel(SolLanguage.EN))
        assertEquals("Run", base.copy(status = "running").compactStatusLabel(SolLanguage.EN))
        assertEquals("Man", base.copy(humanTakeover = true).compactStatusLabel(SolLanguage.EN))
        assertEquals("Off", base.copy(displayId = -1).compactStatusLabel(SolLanguage.EN))
        assertEquals("Safe", base.copy(isSecureProtected = true).compactStatusLabel(SolLanguage.EN))
        assertNotEquals("ed", base.copy(status = "done").compactStatusLabel(SolLanguage.EN))
        assertNotEquals("ed", base.copy(status = "cancelled").compactStatusLabel(SolLanguage.EN))
    }

    @Test fun dockStatePhaseRespectsEnumStatusKindAcrossLocales() {
        assertEquals(DockPhase.ERROR, DockState(status = "Localized error", statusKind = DockStatusKind.ERROR).phase)
        assertEquals(DockPhase.PAUSED, DockState(status = "Localized stopped", statusKind = DockStatusKind.PAUSED).phase)
        val raw = DockState(status = "设置", rawStatus = true)
        assertEquals("设置", raw.dockNotice)
    }

    @Test fun countryCodeLabelsHaveNoMixedChineseInNonChineseLocales() {
        val ukEn = SolAccountAuthManager.localizedCountryName("+44", SolLanguage.EN)
        val frJa = SolAccountAuthManager.localizedCountryName("+33", SolLanguage.JA)
        assertFalse("UK English label must not contain Chinese: $ukEn", ukEn.any { it in '\u4e00'..'\u9fff' })
        assertFalse("France Japanese label must not contain Chinese '法国': $frJa", "法国" in frJa)
    }
}
