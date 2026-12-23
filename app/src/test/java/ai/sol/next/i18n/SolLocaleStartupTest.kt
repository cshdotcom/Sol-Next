// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.i18n

import org.junit.Assert.*
import org.junit.Test

class SolLocaleStartupTest {
    @Test fun alternatingLanguagesKeepsSharedTablesAndCorrectCopy() {
        val langs = SolLanguage.entries
        val strings = langs.associateWith(SolI18n::stringsFor)
        val copy = langs.associateWith(SolGlobalEqualityCopy::forLanguage)
        for (lang in langs.reversed()) {
            assertSame(strings.getValue(lang), SolI18n.stringsFor(lang))
            assertSame(copy.getValue(lang), SolGlobalEqualityCopy.forLanguage(lang))
        }
        assertEquals("关闭", strings.getValue(SolLanguage.ZH_CN).close)
        assertEquals("Close", strings.getValue(SolLanguage.EN).close)
    }

    @Test fun dynamicPatternIsExactAndWhitespaceIsPreserved() {
        assertEquals("  Task reports · 97\n", SolProductLocalizer.tr(SolLanguage.EN,"  任务报告 · 97\n"))
        assertNull(SolProductLocalizer.tr(SolLanguage.EN,"x任务报告 · 97"))
        assertEquals("Task reports · 12", SolProductLocalizer.tr(SolLanguage.EN,"任务报告 · 12"))
    }
}
