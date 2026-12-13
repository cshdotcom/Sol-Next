package ai.sol.next.canvas

import ai.sol.next.core.net.LiveStats
import org.junit.Assert.*
import org.junit.Test

class TurnUsageBreakdownTest {
    private val labels = TurnUsageText("zh-CN")
    private val stats = LiveStats(1, 0, 1, false, 1200, 60, 1260, 720, 0, 60.0, 0, null, null, 200, 10.0)

    @Test fun uncachedHeadlineRetainsTotalAndSeparatesCacheFromLocalSavings() {
        val primary = labels.primary(stats)
        assertTrue(primary.startsWith("未缓存输入 + 输出 540 Token"))
        assertTrue(primary.contains("总量 1260"))
        assertEquals("480", labels.details(stats).toMap()["未命中缓存的输入"])
        assertEquals("缓存命中 · Token 60% (720) · 请求 100% (1/1)", labels.cacheSummary(stats))
        assertTrue(labels.secondary(stats).contains("压缩少发 200 Token"))
        assertTrue(labels.footer(stats).contains("服务商账单"))
        assertTrue(labels.primary(stats.copy(cacheRead = 0L, cachePercent = 0.0)).startsWith("未缓存输入 + 输出 1260"))
        assertTrue(labels.primary(stats.copy(cacheRead = 1200L, cachePercent = 100.0)).startsWith("未缓存输入 + 输出 60 "))
    }

    @Test fun unknownIncompleteOrInconsistentCountersNeverProduceAnUncachedHeadline() {
        for (s in listOf(stats.copy(active = 1), stats.copy(cacheRead = null), stats.copy(cacheRead = 1201),
            stats.copy(input = null), stats.copy(incomplete = true), stats.copy(requests = 2),
            stats.copy(total = 1261), stats.copy(output = null))) {
            assertFalse(labels.primary(s).contains("未缓存输入"))
            assertFalse(labels.primary(s).contains("540"))
        }
    }

    @Test fun partialTotalAndPartialCacheShowTheirOwnCoverageAndDenominators() {
        val partial = stats.copy(
            requests = 4, reported = 3, incomplete = true, total = null, input = null, cacheRead = null,
            cachePercent = null, totalSampleRequests = 3, reportedTotal = 840,
            cacheSampleRequests = 2, cacheSampleRead = 100, cacheSampleInput = 400, cacheSamplePercent = 25.0,
            cacheEligibleRequests = 2, cacheHitRequests = 1,
        )
        assertEquals("已回报 840 Token · 覆盖 3/4", labels.primary(partial))
        assertEquals("缓存命中 · Token 25% (100) · 请求 50% (1/2) · 覆盖 2/4", labels.cacheSummary(partial))
        val details = labels.details(partial).toMap()
        assertEquals("400", details["已回报样本输入"])
        assertEquals("未报告", details["本轮处理总量"])
        assertEquals("25%", details["样本 Token 命中率"])
        assertEquals("50% (1/2)", details["请求命中率"])
        assertFalse(details.containsKey("Token 命中率"))
    }

    @Test fun explicitZeroIsDifferentFromUnknownAndCharactersAreNotTokens() {
        val absent = stats.copy(cacheRead = null, cachePercent = null, savedTokens = null, savedPercent = null)
        assertEquals("缓存命中 · 未报告", labels.cacheSummary(absent))
        assertEquals("无压缩对照", labels.secondary(absent))
        assertTrue(labels.secondary(absent.copy(savedCharacters = 180L)).contains("压缩少发 180 字符"))
        val zeros = stats.copy(cacheRead = 0L, cachePercent = 0.0, savedTokens = 0L, savedPercent = null, cacheHitRequests = 0)
        assertEquals("缓存命中 · Token 0% (0) · 请求 0% (0/1)", labels.cacheSummary(zeros))
        assertTrue(labels.secondary(zeros).contains("压缩少发 0 Token"))
    }

    @Test fun estimatedAndExactSavingsAreNeverCombinedOrDeductedFromReceipts() {
        val mixed = stats.copy(referenceSavedTokens = 67, savedCharacters = 431)
        assertTrue(labels.secondary(mixed).contains("压缩少发 200 Token"))
        assertTrue(labels.secondary(mixed).contains("估算少发 ≈67 Token"))
        assertFalse(labels.secondary(mixed).contains("267"))
        assertEquals("431", labels.details(mixed).toMap()["压缩少发 字符"])
        assertTrue(labels.explanation(mixed).contains("o200k_base"))
        assertEquals(labels.primary(stats), labels.primary(mixed))
        val referenceOnly = mixed.copy(savedTokens = null, savedPercent = null)
        assertTrue(labels.secondary(referenceOnly).contains("估算少发 ≈67 Token"))
        assertFalse(labels.secondary(referenceOnly).contains("压缩少发 67"))
    }

    @Test fun localizedSummariesKeepSmallPercentagesAndUseCorrectSpeedUnits() {
        val running = stats.copy(active = 1, incomplete = true, bytesPerSecond = 15.75, tokensPerSecond = 70.0)
        assertTrue(labels.secondary(running).contains("15.8 B/s"))
        assertFalse(labels.secondary(running).contains("Token/s"))
        val small = stats.copy(input = 10000L, total = 10060L, cacheRead = 1L, cachePercent = 0.01, tokensPerSecond = 3.5)
        assertTrue(TurnUsageText("en").cacheSummary(small).contains("<0.1%"))
        assertTrue(TurnUsageText("ru").cacheSummary(small).contains("<0,1%"))
        assertTrue(TurnUsageText("ru").secondary(small).contains("3,5 токенов/с"))
        assertTrue(TurnUsageText("en").primary(small).contains("Total 10060"))
    }

    @Test fun nearPerfectTokenRateIsNotRoundedUpAndEmptyInputsDoNotAddRequestHits() {
        val almost = stats.copy(input = 10000, cacheRead = 9999, cachePercent = 99.99)
        assertTrue(labels.cacheSummary(almost).contains("Token >99.9%"))
        val empty = stats.copy(input = 0, cacheRead = 0, cachePercent = null, cacheEligibleRequests = 0, cacheHitRequests = 0)
        assertFalse(labels.cacheSummary(empty).contains("%"))
        assertEquals("未报告", labels.details(empty).toMap()["请求命中率"])
    }
}
