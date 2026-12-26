// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.session

import ai.sol.next.core.frontier.SolDeepResearchEngine
import ai.sol.next.core.travel.HotelQuoteEvidence
import ai.sol.next.superapp.SolSearchEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SolSessionHubSearchTest {
    @Test fun refusedHotelSearchNeverFallsBackToUnfilteredCityResults() = runBlocking {
        val query = "北京王府井附近酒店日期房价"
        val result = SolSessionHub.initialWebSearch(
            query, voiceMode = false,
            liveSearch = { text, limit, budget ->
                assertEquals(query, text)
                assertEquals(5, limit)
                assertEquals(14_000L, budget)
                SolSearchEngine.SearchResponse(
                    false, text, "多来源检索", 120L, error = "未找到相关酒店",
                    warnings = listOf("来源受限"),
                )
            },
            quickSearch = { _, _ -> error("must not rerun the public sources") },
        )
        val context = result.context(query, "2026-12-26 17:00")
        assertTrue(result.hits.isEmpty())
        assertTrue(context.contains("【首轮联网检索已尝试：$query】"))
        assertTrue(context.contains("来源受限"))
        assertTrue(context.contains("未找到相关酒店"))
        assertFalse(context.contains("已完成首轮联网检索"))
    }

    @Test fun voiceRetainsHotelEvidenceAndWarningsFromPartialSources() = runBlocking {
        val query = "王府井酒店"
        val result = SolSessionHub.initialWebSearch(
            query, voiceMode = true,
            liveSearch = { text, limit, budget ->
                assertEquals(3, limit)
                assertEquals(8_500L, budget)
                SolSearchEngine.SearchResponse(
                    true, text, "多来源检索", 100L,
                    hits = listOf(SolSearchEngine.SearchHit(
                        "王府井酒店", "https://example.test/hotel", "每晚 ¥580 起", "公开来源",
                        HotelQuoteEvidence(observedAtEpochMs = 0L, startingPrices = listOf("¥580")),
                    )),
                    warnings = listOf("另一来源超时"),
                )
            },
            quickSearch = { _, _ -> error("must not rerun the public sources") },
        )
        val context = result.context(query, "2026-12-26 17:00")
        assertEquals(1, result.hits.size)
        assertTrue(context.contains("已完成首轮联网检索"))
        assertTrue(context.contains("2026-12-26 17:00"))
        assertTrue(context.contains("1970-01-01T00:00:00Z"))
        assertTrue(context.contains("起价线索"))
        assertTrue(context.contains("公开来源"))
        assertTrue(context.contains("多来源检索"))
        assertTrue(context.contains("另一来源超时"))
    }

    @Test fun factualQueryKeepsTheGeneralSearchRoute() = runBlocking {
        val source = SolDeepResearchEngine.WebSource(1, "天气", "https://example.test/weather", "晴")
        val result = SolSessionHub.initialWebSearch(
            "北京天气", voiceMode = false,
            liveSearch = { _, _, _ -> error("weather is not a price lookup") },
            quickSearch = { _, _ -> listOf(source) },
        )
        assertEquals(listOf(source), result.hits)
    }

    @Test(expected = CancellationException::class)
    fun cancellingNonHotelPriceSearchPropagatesToTheChat() {
        runBlocking {
            SolSessionHub.initialWebSearch(
                "北京到广州机票", voiceMode = false,
                liveSearch = { _, _, _ -> throw CancellationException("stopped") },
                quickSearch = { _, _ -> error("must not rerun the public sources") },
            )
        }
    }
}
