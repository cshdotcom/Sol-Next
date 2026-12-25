// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MobileTipsTest {
    private val zh = mobileTipsCatalog(false)
    private val en = mobileTipsCatalog(true)

    @Test fun stableIdsAndRoutesAcrossLanguages() {
        assertEquals(zh.map { it.id }, en.map { it.id })
        assertEquals(zh.map { it.action }, en.map { it.action })
        assertEquals(zh.size, zh.map { it.id }.toSet().size)
        assertEquals(TipsSection.entries.toSet(), en.map { it.section }.toSet())
        assertEquals(TipsAction.entries.toSet(), zh.map { it.action }.toSet())
        for (item in zh + en) {
            assertTrue(item.steps.size >= 3)
            assertTrue(item.steps.none { it.isBlank() })
            assertTrue(item.title.isNotBlank() && item.example.isNotBlank() && item.summary.isNotBlank())
        }
    }

    @Test fun autoPresentationRequiresLoginAndEligibilityAndDoesNotCrossBuildsOrAccounts() {
        val seen = setOf(mobileTipsShownKey("account-a", 1095))
        fun open(owner: String, build: Int, eligible: Boolean = true, manual: Boolean = false) =
            mobileTipsShouldOpen(owner, eligible, mobileTipsShownKey(owner, build) in seen, manual)
        assertFalse(open("", 1095))
        assertFalse(open("  ", 1095, manual = true))
        assertFalse(open("account-a", 1095))
        assertFalse(open("account-a", 1096, eligible = false))
        assertTrue(open("account-a", 1096))
        assertTrue(open("account-b", 1095))
        assertTrue(open("account-a", 1095, eligible = false, manual = true))
    }

    @Test fun searchMatchesStepsAndKeywordsIrrespectiveOfCaseOrSpacing() {
        fun find(query: String) = filterMobileTips(zh, query, "all", emptySet(), emptySet()).map { it.id }
        assertEquals(zh.size, find("    ").size)
        assertEquals(listOf("connect"), find("  无线调试   AdB  "))
        assertEquals(listOf("result"), find("引用结果 任务详情"))
        assertTrue(find("automatic  UPDATES").contains("packs"))
        assertTrue(find("zz-no-such-feature").isEmpty())
    }

    @Test fun categoriesIntersectSearchAndSavedAndReadState() {
        fun filter(category: String, query: String = "") =
            filterMobileTips(en, query, category, setOf("chat", "talk", "expired"), setOf("talk")).map { it.id }
        assertEquals(listOf("chat","talk"), filter("saved"))
        assertEquals(listOf("talk"), filter("saved", "microphone"))
        assertFalse("talk" in filter("unread"))
        assertEquals(listOf("skydive", "talk"), filter(TipsSection.VOICE.name))
        assertTrue(filter("new").containsAll(listOf("community", "skydive", "talk", "packs", "system")))
        assertNotEquals(zh.single { it.id == "talk" }.action.route, zh.single { it.id == "skydive" }.action.route)
    }
}
