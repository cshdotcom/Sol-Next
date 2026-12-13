package ai.sol.next.i18n

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SubmissionCopyTest {
    @Test fun simplifiedChineseMatchesTheComposerAndVoicePrompt() {
        val expected = SubmissionCopy(
            title = "这条消息怎么处理？",
            chatHint = "给出分析和建议，不操作手机",
            taskHint = "调用工具，按需操作 App 并核对结果",
            execute = "用任务模式执行这一次",
            chat = "用对话模式回答",
            cancel = "取消，保留草稿",
            withAttachment = "含附件",
            running = "选择对话不会打断正在执行的任务。",
        )
        assertEquals(expected, SubmissionCopy.forLanguage(SolLanguage.ZH_CN))
        assertEquals(expected, SubmissionCopy.forCode("zh-Hans-SG"))
    }

    @Test fun allLanguagesHaveDistinctActionsAndLocalizedSingleLineCopy() {
        val english = SubmissionCopy.forLanguage(SolLanguage.EN)
        val fields = SubmissionCopy::class.java.declaredFields.filter { it.type == String::class.java }
        assertEquals(8, fields.size)
        for (language in SolLanguage.entries) {
            val copy = SubmissionCopy.forLanguage(language)
            assertEquals(language.code, 3, setOf(copy.chat, copy.execute, copy.cancel).size)
            assertNotEquals(language.code, copy.chatHint, copy.taskHint)
            for (field in fields) {
                field.isAccessible = true
                val value = field.get(copy) as String
                val id = "${language.code}.${field.name}"
                assertTrue(id, value.isNotBlank())
                assertEquals(id, value.trim(), value)
                assertFalse(id, value.any { it.isISOControl() || it == '\uFFFD' })
                if (language != SolLanguage.EN) assertNotEquals(id, field.get(english), value)
                if (language.isRtl) assertFalse(id, value.any { it in "→›" })
            }
        }
    }

    @Test fun voiceAndUiResolveTheSameCopyForAllSupportedTags() {
        for (language in SolLanguage.entries) {
            val copy = SubmissionCopy.forLanguage(language)
            for (code in listOf(language.code, language.bcp47Tag, language.speechLocaleTag)) {
                assertEquals(code, copy, SubmissionCopy.forCode(code))
                assertEquals(code, copy, SubmissionCopy.forCode(" ${code.uppercase().replace('-', '_')} "))
            }
        }
    }

    @Test fun regionalAndLegacyCodesFollowTheSharedLanguageResolver() {
        for ((code, language) in mapOf(
            "zh-Hant-HK" to SolLanguage.ZH_TW,
            "zh-HK" to SolLanguage.ZH_TW,
            "zh" to SolLanguage.ZH_CN,
            "ru_KZ" to SolLanguage.RU,
            "es-419" to SolLanguage.ES,
            "in-ID" to SolLanguage.ID,
            "iw-IL" to SolLanguage.HE,
            "no-NO" to SolLanguage.NB,
            "fil-PH" to SolLanguage.TL,
            "unknown" to SolLanguage.EN,
            "" to SolLanguage.EN,
        )) {
            assertEquals(code, SubmissionCopy.forLanguage(language), SubmissionCopy.forCode(code))
        }
    }
}
