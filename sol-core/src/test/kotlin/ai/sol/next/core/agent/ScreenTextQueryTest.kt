// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.core.agent

import java.text.Normalizer
import java.util.Locale
import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test

class ScreenTextQueryTest {
    private fun row(label: String) = UiElement(1, "text", label, bounds = UiBounds(10, 10, 100, 60))

    @Test fun aFirstRowMatchDoesNotInspectTheRestOfThePage() {
        val elements = object : AbstractList<UiElement>() {
            override val size = 120
            override fun get(index: Int): UiElement {
                check(index == 0) { "Scanned past the first match at row $index" }
                return row("  编号１２号  ")
            }
        }
        val frame = UiSnapshot(1, elements = elements)
        val query = LocalScreenAgent.LineQuery("12")
        assertEquals("编号１２号", query.first(frame))
        assertEquals("编号１２号", query.firstNative(frame))
    }

    @Test fun onlyDistinctReadableRowsCountTowardTheLimit() {
        val prefix = List(63) { row("条目$it") } + row("  条目1 ") + row("  ")
        val frame = UiSnapshot(1, elements = prefix + row("第六十四条") + row("最后一条"))
        assertEquals("第六十四条", LocalScreenAgent.LineQuery("第六十四条").first(frame))
        val query = LocalScreenAgent.LineQuery("最后一条")
        assertNull(query.first(frame))
        // The probe used to decide whether to capture the screen still sees the full native tree.
        assertEquals("最后一条", query.firstNative(frame))
    }

    @Test fun queriesRecheckEachFrameAndNativeProbesRejectOcrAndRestrictedRows() {
        val query = LocalScreenAgent.LineQuery("编号")
        val hidden = listOf(
            row("编号输入").copy(editable = true),
            row("编号失效").copy(bounds = UiBounds(2, 3, 2, 4)),
            row("编号隐藏").copy(resourceId = "app:id/inputPassword"),
            row("验证码编号"),
        )
        val frame = UiSnapshot(1, elements = hidden + row("编号图像").copy(fromOcr = true))
        assertEquals("编号图像", query.first(frame))
        assertNull(query.firstNative(frame))
        val next = UiSnapshot(2, elements = hidden + row("编号更新"))
        assertEquals("编号更新", query.first(next))
        assertEquals("编号更新", query.firstNative(next))
        assertNull(query.first(UiSnapshot(3, elements = hidden)))
    }

    @Test fun fastPathIsEquivalentForCjkDigitsMixedCaseAndCompatibilityForms() {
        val sep = Regex("""[\s\p{Z}\u200b\u200c\u200d]+""")
        val rng = Random(1062)
        val alphabet = "关于这只是筛选0123456789ABZ轻松 ＡⅣ２４ ̈\u200b\u200c\u200d\t\u00a0"
        val cases = listOf("我的收藏","abc","001","Ａ１２","大\u200b写","😀", "İ","", "控制台：测试") +
            List(1000) { CharArray(rng.nextInt(0,38)) { alphabet.random(rng) }.concatToString() }
        for (raw in cases) {
            val ref = Normalizer.normalize(raw.trim(), Normalizer.Form.NFKC).lowercase(Locale.ROOT).replace(sep, "")
            assertEquals(ref, LocalActionRanker.normalize(raw))
        }
    }

    @Test fun numericChecksDoNotAcceptAnotherPriceOrClock() {
        val q = LocalScreenAgent.LineQuery("００")
        for (other in listOf("50900","10:00","10：00","1.00","000","00.3","00:00",""))
            assertFalse(other, q.matches(LocalActionRanker.normalize(other)))
        assertTrue(q.matches("编号00号"))
        assertTrue(LocalScreenAgent.LineQuery("收藏").matches("我的收藏"))
        assertFalse(LocalScreenAgent.LineQuery(" ").matches("任何内容"))
    }
}
