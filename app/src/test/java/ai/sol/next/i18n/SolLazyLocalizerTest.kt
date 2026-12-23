// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.i18n

import org.junit.Assert.assertEquals
import org.junit.Test

class SolLazyLocalizerTest {
    @Test fun languageChangesKeepStaticDynamicAndFallbackLabels() {
        val text = "添加附件与工具"
        val engine = SolZeroBlindspotLocalizer
        repeat(3) {
            assertEquals(text, engine.tr(SolLanguage.ZH_CN, text, "ignored"))
            assertEquals("添付ファイルとツールを追加", engine.tr(SolLanguage.JA, text))
            assertEquals("稼働中 :1234", engine.tr(SolLanguage.JA, "运行中 :1234"))
            assertEquals("Custom", engine.tr(SolLanguage.EN, "自定义的测试标签AB", "Custom"))
            assertEquals("輸入鍵盤", engine.translateDynamicUiText("输入键盘", SolLanguage.ZH_TW))
        }
    }

    @Test fun translatedCountersRequireFullMatch() {
        val engine = SolZeroBlindspotLocalizer
        val original = "其他运行中 :1234"
        assertEquals(original, engine.translateDynamicUiText(original, SolLanguage.EN))
        assertEquals("Running :1234", engine.translateDynamicUiText("运行中 :1234", SolLanguage.EN))
        assertEquals("8 Reports", engine.translateDynamicUiText("8 份", SolLanguage.EN))
    }
}
