// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.superapp

import ai.sol.next.core.hyper.BrowserBatchRequest
import ai.sol.next.core.hyper.BrowserBatchResult
import ai.sol.next.core.hyper.BrowserStep
import ai.sol.next.core.hyper.SolHyperBrowserPort
import android.icu.text.Transliterator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.UUID

/** Only a single, explicitly named property for tonight. Richer tasks stay on the agent. */
internal object HotelRateLookup {
    private val request = Regex(
        """(?:请)?(?:帮我|帮忙)?(?:深度搜索|搜索|查询|查一下|搜一下|查查|查|搜)?\s*(?:今天晚上|今晚|今天夜里)\s*""" +
            """([\p{IsHan}A-Za-z0-9·]{3,24}(?:酒店|宾馆|度假村))\s*(?:的)?(套房|商务套房|行政套房|豪华套房|亲子套房|大床房|双床房)\s*(?:一晚)?(?:多少钱|什么价格|价格|房价|报价|多少元)[?？。]?"""
    )
    private val otherTask = Regex("比较|比价|对比|附近|周边|推荐|打开|帮我|下单|预订|预定|携程|同程|飞猪|美团|去哪儿|酒店.+酒店|[几哪]家|虚拟屏|不要|不许|联网|搜索|[一二两三四五六七八九0-9]+[间人位晚]|app", RegexOption.IGNORE_CASE)
    internal data class Stay(val hotel: String, val room: String, val date: LocalDate) {
        val end: LocalDate get() = date.plusDays(1)
        fun unverified(reason: String) = "暂未核实${hotel}${room}今晚的价格。$reason"
    }
    fun parse(text: String, date: LocalDate = LocalDate.now()): Stay? {
        if (text.length !in 9..72 || '\n' in text) return null
        val (_, hotel, room) = request.matchEntire(text.trim())?.groupValues ?: return null
        if (otherTask.containsMatchIn(hotel) || hotel.removeSuffix("酒店").contains("酒店")) return null
        return Stay(hotel, room, date)
    }
    fun wantsDeepSearch(text: String): Boolean = text.substringBefore("今晚")
        .substringBefore("今天").contains("深度搜索")

    fun property(query: String) = parse(query)?.hotel

    private val tripHosts = setOf("hk.trip.com", "tw.trip.com", "www.trip.com")
    private val converter by lazy { runCatching { Transliterator.getInstance("Traditional-Simplified") }.getOrNull() }
    fun simplified(text: String, host: String): String {
        if (host !in tripHosts) return text
        val c = converter ?: return text
        return synchronized(c) { c.transliterate(text) }
    }

    private val tripPath = Regex("""/hotels/[-a-z0-9]+-hotel-detail-\d{1,12}/[-a-z0-9]+/?""")
    fun tripPage(stay: Stay, hit: SolSearchEngine.SearchHit): String? {
        val url = hit.url.toHttpUrlOrNull() ?: return null
        if (url.host !in tripHosts ||
            !url.isHttps || url.port != 443 || url.username.isNotBlank() || url.password.isNotBlank() ||
            !tripPath.matches(url.encodedPath) || stay.hotel !in simplified(hit.title, url.host).replace(" ", "").replace("饭店", "酒店")) return null
        return url.newBuilder().host("hk.trip.com").encodedPath(url.encodedPath.trimEnd('/') + "/")
            .query(null).fragment(null).addQueryParameter("checkIn", stay.date.toString())
            .addQueryParameter("checkOut", stay.end.toString()).addQueryParameter("adult","2")
            .addQueryParameter("children","0").addQueryParameter("curr","CNY").build().toString()
    }

    private fun ctripPage(stay: Stay, hit: SolSearchEngine.SearchHit): String? {
        val url = hit.url.toHttpUrlOrNull() ?: return null
        if (stay.hotel !in hit.title.replace(" ", "") || !url.isHttps || url.port != 443 ||
            url.host != "hotels.ctrip.com" || url.username.isNotEmpty() || url.password.isNotEmpty() ||
            !Regex("""/hotels/\d{1,12}\.html""").matches(url.encodedPath)) return null
        return url.newBuilder().query(null).fragment(null).addQueryParameter("checkin", stay.date.toString())
            .addQueryParameter("checkout", stay.end.toString()).addQueryParameter("adult", "2")
            .addQueryParameter("room", "1").build().toString()
    }

    /**
     * Each source delivers one batch before global ranking. Start loading one property as
     * soon as it is available, but do not publish its rates until discovery has finished.
     */
    internal class Pages(val stay: Stay) {
        private val trips = linkedMapOf<String, String>()
        private val ctripLinks = linkedSetOf<String>()
        private val roomNames = linkedMapOf<String, Set<String>>()
        private val first = CompletableDeferred<String>()

        val hasTrip get() = synchronized(this) { trips.isNotEmpty() }
        val ambiguous get() = trips.size > 1
        val trip get() = trips.values.singleOrNull()
        val ctrip get() = ctripLinks.singleOrNull()?.takeIf { link ->
            // Only pair the alternate booking link with the same property.
            trips.isEmpty() || trips.keys.singleOrNull() == link.substringBefore(".html").substringAfterLast('/')
        }
        suspend fun awaitTrip() = first.await()

        @Synchronized fun accept(hits: List<SolSearchEngine.SearchHit>) {
            for (hit in hits) {
                val link = tripPage(stay, hit)
                if (link != null) {
                    // Localized slugs may differ. The numeric property ID is stable.
                    trips.putIfAbsent(link.substringAfter("-hotel-detail-").substringBefore('/'), link)
                } else {
                    ctripPage(stay, hit)?.let(ctripLinks::add)
                }
            }
            trip?.let { first.complete(it) }
        }

        fun withRoomHeading(hit: SolSearchEngine.SearchHit, content: String?): SolSearchEngine.SearchHit {
            if (content.isNullOrBlank()) return hit
            val host = hit.url.toHttpUrlOrNull()?.host ?: return hit
            if (host !in tripHosts && host != "hotels.ctrip.com") return hit
            val text = simplified(content.take(12_000), host)
            val heading = text.lineSequence().take(12).firstOrNull { it.startsWith("# ") }
                ?.removePrefix("# ")?.trim()?.takeIf { it.length in 3..100 && stay.hotel in it }
            // Localized result titles can be English. Only the main property heading can
            // substitute for one, never a mention in recommendations or in a review.
            val candidate = if (heading != null && !SolSearchEngine.containsCjk(hit.title)) {
                hit.copy(title = heading)
            } else hit
            val link = tripPage(stay, candidate) ?: ctripPage(stay, candidate) ?: return hit
            val rooms = text.lineSequence().map { it.trim().trimStart('#', ' ').trim('*') }
                .filter { it.endsWith(stay.room) && roomHeading.matches(it) }.take(3).toSet()
            if (rooms.isNotEmpty()) synchronized(this) { roomNames[link] = rooms }
            return candidate
        }

        fun roomHint(): String? {
            if (ambiguous) return null
            val names = roomNames[trip] ?: roomNames[ctrip] ?: return null
            return "公开房型介绍列有" + names.joinToString("、") + "，今晚的库存和价格仍需确认。"
        }

        private companion object {
            val roomHeading = Regex("""(?:[0-9]{2,3}度)?(?:高级|豪华|行政|商务|亲子|家庭|景观|观景|城景|江景|湖景|海景|尊享|精选|舒适|标准|总统|复式|园景|全景){0,3}(?:套房|大床房|双床房)""")
        }
    }

    suspend fun answer(
        text: String,
        engine: SolSearchEngine,
        browser: SolHyperBrowserPort,
        timeoutMs: Long = 18_000L,
    ): String? {
        val stay = parse(text) ?: return null
        val pages = Pages(stay)
        val rates = withTimeoutOrNull(timeoutMs) {
            try {
                coroutineScope {
                    val quote = async { read(stay, pages.awaitTrip(), browser) }
                    try {
                        val result = engine.discoverHotel(text, pages)
                        when {
                            pages.ambiguous -> stay.unverified("找到多家同名酒店，请补充城市或门店名。")
                            pages.trip != null -> quote.await()
                            pages.ctrip != null -> stay.unverified("找到了携程详情页，尚未核实该房型含税总价。")
                            else -> stay.unverified(result.error.ifBlank { "未找到与酒店名称一致的公开房型页。" })
                        }
                    } finally {
                        quote.cancel()
                    }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                stay.unverified("读取公开报价时出错，已停止查询。")
            }
        } ?: stay.unverified("本次查价超时，已停止等待。")
        val at = LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm"))
        return buildString {
            appendLine(rates)
            if (rates.startsWith("暂未核实")) pages.roomHint()?.let { appendLine(it) }
            appendLine()
            appendLine("$at 查询，按 ${stay.date} 入住、${stay.end} 退房，1 间、2 位成人。")
            pages.trip?.let { appendLine("[Trip.com 房型与实时价格]($it)") }
            pages.ctrip?.let { appendLine("[携程酒店详情]($it)") }
        }.trim()
    }

    private suspend fun read(stay: Stay, url: String, browser: SolHyperBrowserPort): String {
        val tab = "hotel-" + UUID.randomUUID()
        val unavailable = stay.unverified("公开页面未显示匹配的含税总价，无法判断是否售罄。")
        val verification = stay.unverified("房型页要求登录或验证，已停止自动查询。")
        fun failure(result: BrowserBatchResult): String? = when {
            result.blocker?.kind in setOf("AUTH_REQUIRED", "CAPTCHA_DETECTED") -> verification
            result.blocker?.kind == "RATE_LIMITED" -> stay.unverified("房型页暂时限制访问，已停止重试。")
            result.stepLogs.any { "timeout" in it } -> stay.unverified("房型页加载超时，已停止等待。")
            result.blocker != null || !result.ok || result.usedHttpFastPath || result.finalUrl != url ->
                stay.unverified("无法读取匹配的公开房型页。")
            else -> null
        }
        suspend fun step(action: BrowserStep) = browser.executeBatch(BrowserBatchRequest(tab, listOf(action)))
        try {
            val opened = step(BrowserStep("open", url = url, timeoutMs = 8_000))
            failure(opened)?.let { return it }
            val script = script(stay, url)
            repeat(12) {
                val page = step(BrowserStep("eval_js", script = script, timeoutMs = 1200))
                failure(page)?.let { return it }
                val body = page.extractedJson
                if (body.startsWith("offer\n")) return format(stay, simplified(body.substringAfter('\n'), "hk.trip.com")) ?: unavailable
                if (body == "verify") return verification
                if (body == "restricted") return stay.unverified("房型页暂时限制访问，已停止重试。")
                if (body == "stop") return unavailable
                // Recheck expanded lists promptly. Poll more slowly for network inventory.
                delay(if (body == "expanded" || body == "prices") 120L else 400L)
            }
            return unavailable
        } finally {
            withContext(NonCancellable) { withTimeoutOrNull(1_000) { browser.closeTab(tab) } }
        }
    }

    internal fun format(stay: Stay, evidence: String): String? {
        val lines = evidence.lines().map { it.replace(Regex("""\s+"""), "") }.filter(String::isNotEmpty)
        if (lines.size < 4) return null
        val (hotel, dates, room) = lines
        if (stay.hotel !in hotel || !room.endsWith(stay.room) || room.length > 28 ||
            listOf(hotel, room).any { it.contains(Regex("""[\[\]<>*|]""")) }) return null
        val day = DateTimeFormatter.ofPattern("M月d日")
        val expected = "${stay.date.format(day)}-${stay.end.format(day)}2名成人"
        if (dates.replace("–", "-") != expected) return null
        val body = lines.drop(3)
        val otherRoom = Regex("""(?:套房|大床房|双床房|家庭房|标准间)(?:[（(].*)?$""")
        if (room !in body || body.any { it != room && otherRoom.containsMatchIn(it) }) return null
        val amount = """((?:\d{1,3}(?:,\d{3})+|\d+)(?:\.\d{1,2})?)"""
        val totalLine = Regex("""总额[（(]连税及附加费[）)][:：]CNY$amount""")
        val roomPrice = Regex("CNY$amount")
        val offers = buildList {
            var start = 0
            for ((index, line) in body.withIndex()) {
                if (line != "预订") continue
                val card = body.subList(start, index)
                start = index + 1
                if (card.count { it == "2位成人的价格" } != 1 ||
                    card.any { "售罄" in it || "已订完" in it || "不可订" in it }) continue
                val i = card.indices.singleOrNull { totalLine.matches(card[it]) } ?: continue
                val total = totalLine.matchEntire(card[i])!!.groupValues[1]
                val base = card.getOrNull(i - 1)?.let { roomPrice.matchEntire(it)?.groupValues?.get(1) }
                val terms = buildList {
                    if (base != null && base != total) add("标价 ¥$base")
                    if ("包括2位住客的早餐" in card) add("含双早")
                    if ("30分钟取消时限" in card) add("30 分钟取消时限")
                    if ("不设退款" in card) add("不退款")
                    if ("网上预付" in card) add("网上预付")
                }
                val gross = total.replace(",", "").toBigDecimalOrNull() ?: continue
                if (gross.signum() <= 0) continue
                add(gross to (listOf("含税 ¥$total") + terms).joinToString("，"))
            }
        }
        if (offers.isEmpty()) return null
        val size = body.firstOrNull { Regex("""\d{1,4}平方米\|[\d-]+楼""").matches(it) }
        val details = listOfNotNull(hotel.take(60), room, size?.replace("|", "，")).joinToString(" · ")
        return "$details\n\n" + offers.sortedBy { it.first }.map { it.second }.distinct().take(3).joinToString("\n") { "- $it" }
    }

    // Only expand room and price lists on the matching public property page. Never select a rate.
    private fun script(stay: Stay, url: String) = """
        (() => {
          if (location.href !== '$url') return 'stop';
          const text = el => (el.innerText || '').trim();
          const page = text(document.body);
          if (/captcha|安全驗證|滑塊驗證|登入後查看/i.test(page)) return 'verify';
          if (/訪問受限|操作過於頻繁/.test(page)) return 'restricted';
          const nodes = Array.from(document.querySelectorAll('div,span,h1,h2,h3,h4,button,p'))
            .filter(e => e.childElementCount < 4 && e.getClientRects().length);
          const expand = (root, re) => {
            const btn = nodes.find(e => root.contains(e) && re.test(text(e)) && !e.closest('a,form'));
            if (!btn || btn.dataset.solRoomExpanded) return false;
            btn.dataset.solRoomExpanded='1';
            btn.click(); return true;
          };
          if (expand(document.body,/^顯示另外\s*\d+\s*個房型$/)) return 'expanded';
          const rooms = nodes.filter(e => /^(?:[^。\n]{1,25})?(?:套房|大床房|雙床房)$/.test(text(e)))
            .filter(e => !Array.from(e.children).some(c=>text(c)===text(e)));
          const room = rooms.find(e => text(e).endsWith('${stay.room.replace("双","雙").replace("亲","親").replace("务","務").replace("华","華")}'));
          if (!room) return 'waiting';
          let card = room.parentElement;
          while (card && !/查看更多價格|總額/.test(text(card))) card=card.parentElement;
          if (!card || card===document.body || new Set(rooms.filter(r=>card.contains(r)).map(text)).size !== 1) return 'stop';
          if (expand(card,/^查看更多價格$/)) return 'prices';
          if (!text(card).includes('總額')) return 'waiting';
          const date = page.slice(0,220).match(/\d+月\d+日\s*[-–]\s*\d+月\d+日\s*2名成人/);
          if (!date) return 'waiting';
          return ['offer',document.title.split(' - ')[0],date[0].replace(/\s/g,''),text(room),text(card)].join('\n');
        })()
    """.trimIndent()
}
