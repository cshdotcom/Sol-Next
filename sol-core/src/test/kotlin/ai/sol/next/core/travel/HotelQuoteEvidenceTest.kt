package ai.sol.next.core.travel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HotelQuoteEvidenceTest {
    @Test fun regionPriceRangeCannotBecomeAnIndividualRoomQuote() {
        val range = HotelQuoteEvidence.extract("這 9 家從 TWD 632 到 5,589 起，價差來自星級與設施。")
        assertTrue("TWD 632" in range.startingPrices)
        assertFalse(range.hasPrice)
        assertFalse(HotelQuoteEvidence.extract("王府井飯店 TWD 632 到 5,589 起").hasPrice)
    }

    @Test
    fun extractsComparableFieldsAndKeepsObservationAsAClue() {
        val evidence = HotelQuoteEvidence.extract(
            "重庆佳宇英皇酒店 2026-12-26 入住 2026-12-27 离店 标准大床房 2人 ¥468/晚 含早餐 免费取消",
            source = "公开搜索",
            observedAtEpochMs = 123L,
            hotelName = "重庆佳宇英皇酒店",
        )

        assertTrue(evidence.hasPrice)
        assertTrue(evidence.dates.contains("2026-12-26"))
        assertTrue(evidence.dates.contains("2026-12-27"))
        assertTrue(evidence.roomHints.any { it.contains("大床") })
        assertTrue(evidence.occupancyHints.any { it.contains("2人") })
        assertTrue(evidence.policyHints.any { it.contains("早餐") })
        assertFalse(evidence.matchesStay("2026-12-26", "2026-12-27", "大床", 2))
        val visibleObservation = evidence.copy(
            source = "Visible OTA page",
            evidenceType = HotelQuoteEvidenceType.VISIBLE_APP_OBSERVATION,
        )
        assertTrue(visibleObservation.matchesStay("2026-12-26", "2026-12-27", "大床", 2))
        assertTrue(evidence.summary().contains("¥468"))
    }

    @Test
    fun blockedPageCannotBecomeComparablePrice() {
        val evidence = HotelQuoteEvidence.extract(
            "Hotel prices ¥468. Checking your browser. 人机验证",
            source = "公开搜索",
            hotelName = "Hotel",
        )
        assertTrue(evidence.hasPrice)
        assertTrue(evidence.isBlocked)
        assertFalse(evidence.matchesStay("2026-12-26", "2026-12-27"))
    }

    @Test
    fun observationsWithDifferentDatesOrRoomTypesAreNotComparable() {
        val a = HotelQuoteEvidence.extract("2026-12-26 2026-12-27 大床房 2人 1间房 ¥468 含早餐 免费取消", "Visible", 12L, "Hotel A")
            .copy(evidenceType = HotelQuoteEvidenceType.VISIBLE_APP_OBSERVATION)
        val b = HotelQuoteEvidence.extract("2026-12-27 2026-12-28 大床房 2人 1间房 ¥488 含早餐 免费取消", "Visible", 13L, "Hotel A")
            .copy(evidenceType = HotelQuoteEvidenceType.VISIBLE_APP_OBSERVATION)
        val c = HotelQuoteEvidence.extract("2026-12-26 2026-12-27 双床房 2人 1间房 ¥468 含早餐 免费取消", "Visible", 14L, "Hotel A")
            .copy(evidenceType = HotelQuoteEvidenceType.VISIBLE_APP_OBSERVATION)
        assertFalse(HotelQuoteEvidence.comparable(a, b))
        assertFalse(HotelQuoteEvidence.comparable(a, c))
        assertTrue(HotelQuoteEvidence.comparable(a, a.copy(observedAtEpochMs = 15L)))
    }

    @Test
    fun excludesVerificationStatusCodesAndSeparatesNightlyFromStayTotal() {
        val statusOnly = HotelQuoteEvidence.extract("酒店 403 页面 429元 请稍后再试 ¥403")
        assertFalse(statusOnly.hasPrice)
        val legitimate = HotelQuoteEvidence.extract("¥403 每晚，另一房型 429元/晚", "Visible", hotelName = "Hotel A")
        assertFalse(legitimate.isBlocked)
        assertEquals(listOf("¥403", "429元"), legitimate.nightlyPrices)
        assertEquals(listOf("¥429"), HotelQuoteEvidence.extract("HTTP 403；实际房价 ¥429").prices)
        assertEquals(listOf("CNY 520"), HotelQuoteEvidence.extract("HTTP/1.1 429 CNY 520").prices)
        assertTrue(HotelQuoteEvidence.extract("HTTP 403 Forbidden").isBlocked)

        val evidence = HotelQuoteEvidence.extract("每晚¥468 总价¥936", "Public Search", hotelName = "Hotel A")
        assertTrue(evidence.prices.containsAll(listOf("¥468", "¥936")))
        assertTrue(evidence.nightlyPrices.contains("¥468"))
        assertFalse(evidence.nightlyPrices.contains("¥936"))
        assertTrue(evidence.totalPrices.contains("¥936"))
        assertFalse(evidence.totalPrices.contains("¥468"))
    }

    @Test
    fun recognizesChineseContiguousEnglishAndForeignCurrencyPrices() {
        val evidence = HotelQuoteEvidence.extract(
            "房费399元起，早餐另计。USD 120，€88，3 guests，2 rooms，不含早餐，不可取消",
            "Result",
            hotelName = "Hotel A",
        )
        assertTrue(evidence.prices.contains("399元"))
        assertTrue(evidence.prices.contains("USD 120"))
        assertTrue(evidence.prices.contains("€88"))
        assertTrue("${evidence.prices} -> ${evidence.currencyCodes}", evidence.currencyCodes.containsAll(listOf("CNY", "USD", "EUR")))
        assertTrue(evidence.occupancyHints.contains("3 guests"))
        assertTrue(evidence.roomCountHints.contains("2 rooms"))
        assertFalse(evidence.occupancyHints.any { it.contains("rooms", ignoreCase = true) })
        assertTrue(evidence.policyHints.contains("不含早餐"))
        assertTrue(evidence.policyHints.contains("不可取消"))
    }

    @Test
    fun separatesStartingPricesFromStayMatchedPriceClues() {
        val startingOnly = HotelQuoteEvidence.extract(
            "酒店低至¥299；房费399元起；starting at USD 80; 起价 US$158.29；¥380/晚起",
            "Public Search",
            hotelName = "Hotel A",
        )

        assertEquals(listOf("¥299", "399元", "USD 80", "US$158.29", "¥380"), startingOnly.prices)
        assertEquals(startingOnly.prices, startingOnly.startingPrices)
        assertTrue(startingOnly.nightlyPrices.isEmpty())
        assertFalse(startingOnly.hasPrice)
        assertTrue(startingOnly.summary().contains("起价线索"))
        assertFalse(startingOnly.matchesStay("2026-12-26", "2026-12-27"))

        val mixed = HotelQuoteEvidence.extract(
            "2026-12-26 入住 2026-12-27 离店 标准大床房 2位成人/1间 ¥299起；入住价 CNY 520 每晚 含税 免费取消",
            "Visible OTA",
            hotelName = "Hotel A",
        ).copy(evidenceType = HotelQuoteEvidenceType.VISIBLE_APP_OBSERVATION)
        assertTrue(mixed.startingPrices.contains("¥299"))
        assertTrue(mixed.hasPrice)
        assertTrue(mixed.nightlyPrices.contains("CNY 520"))
        assertFalse(mixed.nightlyPrices.contains("¥299"))
        assertTrue(mixed.policyHints.contains("含税"))
        assertTrue(mixed.policyHints.contains("免费取消"))
        assertEquals(listOf("2位成人"), mixed.occupancyHints)
        assertEquals(listOf("1间"), mixed.roomCountHints)
        assertTrue(mixed.matchesStay("2026-12-26", "2026-12-27", roomType = "大床", guests = 2, rooms = 1))
        assertFalse(mixed.matchesStay("2026-12-26", "2026-12-27", roomType = "大床", guests = 2, rooms = 2))
    }

    @Test
    fun priceMarkersRemainWithinTheMatchingClauseAndAmount() {
        val mixed = HotelQuoteEvidence.extract("¥299/晚起 CNY 520, 总价¥1,040.50。每晚\n¥429")
        assertEquals(listOf("¥299", "CNY 520", "¥1,040.50", "¥429"), mixed.prices)
        assertEquals(listOf("¥299"), mixed.startingPrices)
        assertEquals(listOf("¥1,040.50"), mixed.totalPrices)
        assertTrue(mixed.nightlyPrices.isEmpty())
        assertTrue(mixed.hasPrice)
        val adjacent = HotelQuoteEvidence.extract("每晚¥403总价¥429")
        assertEquals(listOf("¥403"), adjacent.nightlyPrices)
        assertEquals(listOf("¥429"), adjacent.totalPrices)
    }

    @Test
    fun unlabelledNumbersDoNotBecomePricesAndStartingMarkerDoesNotLeakAcrossSentences() {
        val evidence = HotelQuoteEvidence.extract(
            "房价起价说明。入住2026-12-26，离店2026-12-27，2人，房间1208号；每晚¥468，含税。",
            "Public Search",
            hotelName = "Hotel A",
        )
        assertTrue(evidence.prices.contains("¥468"))
        assertFalse(evidence.startingPrices.contains("¥468"))
        assertFalse(evidence.prices.any { it == "1208" })

        val nextLine = HotelQuoteEvidence.extract("起价说明\n¥468 每晚", "Public Search")
        assertFalse(nextLine.startingPrices.contains("¥468"))
    }

    @Test
    fun priceTrendRequiresSameKnownHotelSourceAndCompleteStayConditions() {
        fun observation(
            price: String,
            source: String = "Visible OTA",
            hotel: String = "Hotel A",
            observedAtEpochMs: Long = 120L,
        ) =
            HotelQuoteEvidence.extract(
                "2026-12-26 2026-12-27 大床房 2人 1间房 $price 含早餐 免费取消",
                source,
                observedAtEpochMs = observedAtEpochMs,
                hotelName = hotel,
            ).copy(evidenceType = HotelQuoteEvidenceType.VISIBLE_APP_OBSERVATION)

        val first = observation("$120")
        val changedPrice = observation("$125", observedAtEpochMs = 121L)
        assertTrue(HotelQuoteEvidence.comparable(first, changedPrice))
        assertFalse(HotelQuoteEvidence.comparable(first, first.copy(observedAtEpochMs = first.observedAtEpochMs)))
        assertFalse(HotelQuoteEvidence.comparable(first, observation("$125", source = "", observedAtEpochMs = 121L)))
        assertFalse(HotelQuoteEvidence.comparable(first, observation("$125", hotel = "Hotel B", observedAtEpochMs = 121L)))
        assertFalse(HotelQuoteEvidence.comparable(first, first.copy(roomHints = emptyList())))
        assertFalse(HotelQuoteEvidence.comparable(first, first.copy(occupancyHints = emptyList())))
        assertFalse(HotelQuoteEvidence.comparable(first, first.copy(roomCountHints = emptyList())))
        assertFalse(HotelQuoteEvidence.comparable(first, first.copy(policyHints = emptyList())))
        assertFalse(HotelQuoteEvidence.comparable(first, first.copy(dates = emptyList())))
        assertFalse(HotelQuoteEvidence.comparable(first, first.copy(currencyCodes = listOf("CNY"))))
    }
}
