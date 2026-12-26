/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License 2.0.
 */

package ai.sol.next.core.travel

import kotlinx.serialization.Serializable
import java.util.Locale

@Serializable
enum class HotelQuoteEvidenceType {
    SEARCH_SNIPPET,
    USER_SHARED_CONTENT,
    VISIBLE_APP_OBSERVATION,
    AUTHORIZED_PARTNER_API,
}

/**
 * Structured clues extracted from a public hotel result or a visible app page.
 * A clue is never a booking confirmation. The caller must still match the stay
 * dates, guests, room and source before treating it as a comparable offer.
 */
@Serializable
data class HotelQuoteEvidence(
    val observedAtEpochMs: Long,
    val source: String = "",
    val evidenceType: HotelQuoteEvidenceType = HotelQuoteEvidenceType.SEARCH_SNIPPET,
    val prices: List<String> = emptyList(),
    /** Prices explicitly marked as a starting/lowest price, which are not a matched stay quote. */
    val startingPrices: List<String> = emptyList(),
    val nightlyPrices: List<String> = emptyList(),
    val totalPrices: List<String> = emptyList(),
    val dates: List<String> = emptyList(),
    val roomHints: List<String> = emptyList(),
    val occupancyHints: List<String> = emptyList(),
    /** Number of booked rooms is distinct from the number of guests. */
    val roomCountHints: List<String> = emptyList(),
    val policyHints: List<String> = emptyList(),
    val blockers: List<String> = emptyList(),
    /** Exact hotel identity supplied by the visible result title or authorized data source. */
    val hotelName: String = "",
    val currencyCodes: List<String> = emptyList(),
) {
    val hasPrice: Boolean get() = prices.any { it !in startingPrices }
    val isBlocked: Boolean get() = blockers.isNotEmpty()

    fun summary(): String = buildString {
        if (prices.any { it !in startingPrices }) {
            append("参考价格 ").append(prices.filterNot { it in startingPrices }.joinToString("、"))
        }
        if (startingPrices.isNotEmpty()) {
            append(if (isNotEmpty()) "；" else "").append("起价线索（不代表当前入住可订价） ")
                .append(startingPrices.joinToString("、"))
        }
        if (nightlyPrices.isNotEmpty()) append(if (isNotEmpty()) "；" else "").append("每晚 ").append(nightlyPrices.joinToString("、"))
        if (totalPrices.isNotEmpty()) append(if (isNotEmpty()) "；" else "").append("总价 ").append(totalPrices.joinToString("、"))
        if (dates.isNotEmpty()) append(if (isNotEmpty()) "；" else "").append("日期 ").append(dates.joinToString("、"))
        if (roomHints.isNotEmpty()) append(if (isNotEmpty()) "；" else "").append("房型 ").append(roomHints.joinToString("、"))
        if (occupancyHints.isNotEmpty()) append(if (isNotEmpty()) "；" else "").append("入住人数 ").append(occupancyHints.joinToString("、"))
        if (roomCountHints.isNotEmpty()) append(if (isNotEmpty()) "；" else "").append("房间数 ").append(roomCountHints.joinToString("、"))
        if (policyHints.isNotEmpty()) append(if (isNotEmpty()) "；" else "").append("政策 ").append(policyHints.joinToString("、"))
        if (blockers.isNotEmpty()) append(if (isNotEmpty()) "；" else "").append("受限 ").append(blockers.joinToString("、"))
        if (isEmpty()) append("未提取到结构化报价字段")
    }

    /** Search snippets and user supplied content never qualify as verified bookable offers. */
    fun matchesStay(
        checkIn: String,
        checkOut: String,
        roomType: String = "",
        guests: Int? = null,
        rooms: Int? = null,
    ): Boolean {
        if (evidenceType != HotelQuoteEvidenceType.VISIBLE_APP_OBSERVATION &&
            evidenceType != HotelQuoteEvidenceType.AUTHORIZED_PARTNER_API) return false
        if (checkIn.isBlank() || checkOut.isBlank() || dates.none { it == checkIn } || dates.none { it == checkOut }) {
            return false
        }
        if (roomType.isNotBlank() && roomHints.none { it.contains(roomType, ignoreCase = true) || roomType.contains(it, ignoreCase = true) }) {
            return false
        }
        if (hotelName.isBlank() || source.isBlank()) return false
        if (roomType.isBlank() && roomHints.isEmpty()) return false
        if (guests == null && occupancyHints.isEmpty()) return false
        if (guests != null && occupancyHints.none { Regex("(?<!\\d)${Regex.escape(guests.toString())}(?!\\d)").containsMatchIn(it) }) {
            return false
        }
        if (rooms != null && roomCountHints.none { Regex("(?<!\\d)${Regex.escape(rooms.toString())}(?!\\d)").containsMatchIn(it) }) {
            return false
        }
        return !isBlocked && hasPrice
    }

    companion object {
        private data class PriceMatch(
            val display: String,
            val currency: String,
            val start: Int,
            val end: Int,
        )

        private const val AMOUNT = "(?:\\d{1,3}(?:,\\d{3})+|\\d+)(?:\\.\\d{1,2})?"
        private val PRICE = Regex(
            "(?:" +
                "(?<prefix>US\\$|CA\\$|AU\\$|NZ\\$|S\\$|HK\\$|NT\\$|人民币|CNY|RMB|USD|EUR|GBP|JPY|KRW|HKD|TWD|CAD|AUD|NZD|[¥￥$€£₹₩₽]) *" +
                "(?<prefixed>$AMOUNT)" +
                "|(?<suffixed>$AMOUNT) *(?<suffix>人民币|港币|新台币|日元|韩元|欧元|美元|英镑|元|CNY|RMB|USD|EUR|GBP|JPY|KRW|HKD|TWD|CAD|AUD|NZD)" +
                ")",
            RegexOption.IGNORE_CASE,
        )
        private val ISO_DATE = Regex("(?<!\\d)\\d{4}[-/.]\\d{1,2}[-/.]\\d{1,2}(?!\\d)")
        private val CJK_DATE = Regex("(?<!\\d)\\d{1,2}月\\d{1,2}日?(?!\\d)")
        private val ROOM = Regex(
            "大床|双床|单床|家庭房|套房|标准房|高级房|豪华房|行政房|海景房|山景房|景观房|\\b(?:king|queen|twin|suite|deluxe|standard)\\b",
            RegexOption.IGNORE_CASE,
        )
        private val OCCUPANCY = Regex("(?<!\\d)\\d+\\s*(?:位\\s*成人|位|人|成人|adults?|guests?)(?![\\p{L}\\d])", RegexOption.IGNORE_CASE)
        private val ROOM_COUNT = Regex("(?<!\\d)\\d+\\s*(?:间客房|间房|间|rooms?)(?![\\p{L}\\d])", RegexOption.IGNORE_CASE)
        private val POLICY = Regex(
            "早餐另计|早餐收费|不含早餐|不含早|不含税|不可取消|不退款|不可退款|breakfast not included|no breakfast|non-refundable|nonrefundable|no refund|含早餐|含早|早餐|早饭|含税|税费|服务费|免费取消|取消|预付|到店付|会员|优惠券|coupon|breakfast|tax|refund|cancel",
            RegexOption.IGNORE_CASE,
        )
        private val BLOCKER = Regex(
            "验证码|人机验证|安全验证|访问受限|请求过于频繁|captcha|verify you are human|access denied|售罄|已售完|不可订|无房",
            RegexOption.IGNORE_CASE,
        )
        private val HTTP_BLOCKER = Regex(
            "HTTP(?:/\\d(?:\\.\\d)?)?\\s*(?:403|429)(?!\\d)|\\b403\\s+forbidden\\b|\\b429\\s+too many requests\\b",
            RegexOption.IGNORE_CASE,
        )
        private val STARTING_PRICE_BEFORE = Regex(
            "(?:最低价?|低至|起步价|起价|從|从|\\bstarting\\s+at|\\bfrom)\\s*[:：]?\\s*(?:每晚\\s*)?$",
            RegexOption.IGNORE_CASE,
        )
        private val STARTING_PRICE_AFTER = Regex(
            "^\\s*[+＋]?\\s*(?:元\\s*)?(?:[/／]\\s*(?:晚|夜|间夜)|每晚)?\\s*(?:起(?!价|步价)|起(?:步)?价\\s*$|or\\s+more\\b)",
            RegexOption.IGNORE_CASE,
        )

        private val STARTING_RANGE = Regex(
            """^\s*(?:到|至|[-~–—])\s*(?:[A-Z]{3}|[¥￥$€£])?\s*$AMOUNT\s*(?:元)?起""",
            RegexOption.IGNORE_CASE,
        )
        private const val BOUNDARIES = "\n，,。.;；|!?！？"

        fun extract(
            text: String,
            source: String = "",
            observedAtEpochMs: Long = System.currentTimeMillis(),
            hotelName: String = "",
        ): HotelQuoteEvidence {
            val clean = text
                .replace(Regex("[\\t\\r\\u00A0 ]+"), " ")
                .replace(Regex("\\n+"), "\n")
                .trim()
            fun unique(regex: Regex): List<String> = regex.findAll(clean).map { it.value.trim() }.filter { it.isNotBlank() }
                .distinctBy { it.lowercase(Locale.ROOT) }.take(12).toList()
            fun parsedPrice(match: MatchResult): PriceMatch? {
                val prefix = match.groups["prefix"]?.value
                val number = match.groups["prefixed"]?.value ?: match.groups["suffixed"]?.value ?: return null
                val suffix = match.groups["suffix"]?.value.orEmpty()
                val digits = number.replace(",", "")
                if (digits == "403" || digits == "429") {
                    val before = clean.substring((match.range.first - 32).coerceAtLeast(0), match.range.first)
                        .takeLastWhile { it !in BOUNDARIES }
                    val after = clean.substring(match.range.last + 1, (match.range.last + 33).coerceAtMost(clean.length))
                        .takeWhile { it !in BOUNDARIES }
                    if ("请稍后再试" in before || "请稍后再试" in after) return null
                }
                val currency = when {
                    prefix != null -> when (prefix.uppercase(Locale.ROOT)) {
                        "人民币", "CNY", "RMB", "¥", "￥" -> "CNY"
                        "USD", "US$", "$" -> "USD"
                        "EUR", "€" -> "EUR"
                        "GBP", "£" -> "GBP"
                        "JPY" -> "JPY"
                        "KRW", "₩" -> "KRW"
                        "HKD", "HK$" -> "HKD"
                        "TWD", "NT$" -> "TWD"
                        "CAD", "CA$" -> "CAD"
                        "AUD", "AU$" -> "AUD"
                        "NZD", "NZ$" -> "NZD"
                        "S$" -> "SGD"
                        "₹" -> "INR"
                        "₽" -> "RUB"
                        else -> "CNY"
                    }
                    else -> when (suffix.lowercase(Locale.ROOT)) {
                        "元", "人民币", "rmb", "cny" -> "CNY"
                        "港币", "hkd" -> "HKD"
                        "新台币", "twd" -> "TWD"
                        "日元", "jpy" -> "JPY"
                        "韩元", "krw" -> "KRW"
                        "欧元", "eur" -> "EUR"
                        "美元", "usd" -> "USD"
                        "英镑", "gbp" -> "GBP"
                        "cad" -> "CAD"
                        "aud" -> "AUD"
                        "nzd" -> "NZD"
                        else -> "CNY"
                    }
                }
                return PriceMatch(match.value.trim(), currency, match.range.first, match.range.last)
            }
            // Mask explicit status codes without moving the offsets of nearby real amounts.
            val priceText = HTTP_BLOCKER.replace(clean) { " ".repeat(it.value.length) }
            val validPrices = PRICE.findAll(priceText).mapNotNull(::parsedPrice).toList()
            val startingPrices = validPrices.filter { price ->
                val beforeStart = (price.start - 40).coerceAtLeast(0)
                val before = clean.substring(beforeStart, price.start)
                    .takeLastWhile { it !in BOUNDARIES }
                val afterEnd = (price.end + 41).coerceAtMost(clean.length)
                val after = clean.substring(price.end + 1, afterEnd)
                    .takeWhile { it !in BOUNDARIES }
                STARTING_PRICE_BEFORE.containsMatchIn(before) || STARTING_PRICE_AFTER.containsMatchIn(after) ||
                    STARTING_RANGE.containsMatchIn(clean.substring(price.end + 1, afterEnd))
            }.map { it.display }.distinctBy { it.lowercase(Locale.ROOT) }.take(12)
            fun markerPriceIndexes(regex: Regex): Set<Int> = regex.findAll(clean).mapNotNull { marker ->
                validPrices.indices
                    .filter { index ->
                        val price = validPrices[index]
                        val from = minOf(marker.range.last, price.end) + 1
                        val to = maxOf(marker.range.first, price.start)
                        to - from in 0..32 && clean.substring(from, to).none { it in BOUNDARIES }
                    }
                    .minByOrNull { index ->
                        val price = validPrices[index]
                        when {
                            marker.range.last < price.start -> (price.start - marker.range.last) * 2
                            marker.range.first > price.end -> (marker.range.first - price.end) * 2 + 1
                            else -> 0
                        }
                    }
            }.toSet()
            val nightlyIndexes = markerPriceIndexes(Regex("每晚|\\bnight(?:ly)?\\b|/晚", RegexOption.IGNORE_CASE))
            val totalIndexes = markerPriceIndexes(Regex("总价|合计|全部|\\btotal\\b|\\bstay\\b", RegexOption.IGNORE_CASE))
            fun selectedPrices(indexes: Set<Int>): List<String> = validPrices.mapIndexedNotNull { index, price ->
                price.display.takeIf { index in indexes && it !in startingPrices }
            }.distinctBy { it.lowercase(Locale.ROOT) }.take(8)
            val currencies = validPrices.map { it.currency }.distinct().take(8)
            return HotelQuoteEvidence(
                observedAtEpochMs = observedAtEpochMs,
                source = source.trim(),
                prices = validPrices.map { it.display }.distinctBy { it.lowercase(Locale.ROOT) }.take(12),
                startingPrices = startingPrices,
                nightlyPrices = selectedPrices(nightlyIndexes),
                totalPrices = selectedPrices(totalIndexes),
                dates = (unique(ISO_DATE) + unique(CJK_DATE)).distinct().take(8),
                roomHints = unique(ROOM),
                occupancyHints = unique(OCCUPANCY),
                roomCountHints = unique(ROOM_COUNT),
                policyHints = unique(POLICY),
                blockers = (unique(BLOCKER) + HTTP_BLOCKER.findAll(clean).map { it.value.trim() })
                    .distinctBy { it.lowercase(Locale.ROOT) }.take(12),
                hotelName = hotelName.trim(),
                currencyCodes = currencies,
            )
        }

        /** Two observations are comparable only when all explicit conditions agree. */
        fun comparable(a: HotelQuoteEvidence, b: HotelQuoteEvidence): Boolean =
            isVerified(a) && isVerified(b) && a.observedAtEpochMs != b.observedAtEpochMs && !a.isBlocked && !b.isBlocked &&
                normalizeIdentity(a.hotelName) == normalizeIdentity(b.hotelName) &&
                normalizeIdentity(a.source) == normalizeIdentity(b.source) &&
                a.dates.size >= 2 && a.dates == b.dates &&
                a.roomHints.isNotEmpty() && a.roomHints == b.roomHints &&
                a.occupancyHints.isNotEmpty() && a.occupancyHints == b.occupancyHints &&
                a.roomCountHints.isNotEmpty() && a.roomCountHints == b.roomCountHints &&
                a.currencyCodes.isNotEmpty() && a.currencyCodes == b.currencyCodes &&
                a.policyHints.isNotEmpty() &&
                a.policyHints == b.policyHints &&
                a.hasPrice && b.hasPrice

        private fun normalizeIdentity(value: String): String =
            value.lowercase(Locale.ROOT).replace(Regex("[^\\p{L}\\p{N}]+"), "")

        private fun isVerified(evidence: HotelQuoteEvidence): Boolean =
            evidence.source.isNotBlank() &&
                (evidence.evidenceType == HotelQuoteEvidenceType.VISIBLE_APP_OBSERVATION ||
                    evidence.evidenceType == HotelQuoteEvidenceType.AUTHORIZED_PARTNER_API)
    }
}
