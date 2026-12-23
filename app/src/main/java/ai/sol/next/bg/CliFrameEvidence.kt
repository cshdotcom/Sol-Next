// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.core.agent.UiElement
import ai.sol.next.core.agent.UiSnapshot
import ai.sol.next.core.graph.CompletionCoverage
import ai.sol.next.core.graph.ExecutionPolicy
import ai.sol.next.core.graph.TaskEvidence

/** The CLI proposes an exact quote. Only the local driver can establish its source and timing. */
internal object CliFrameEvidence {
    data class Verdict(val verified: Boolean, val summary: String)
    val missing = Verdict(false, "未在同一屏连续核对到有效结果，勿重复操作。")

    private fun pattern(expression: String) = Regex(expression, RegexOption.IGNORE_CASE)
    private val compound = pattern(
        """[、；;\n]|然后|接着|之后|随后|同时|并且|以及|分别|依次|全部|所有|每个|逐一|再去|再把|并|和|与|\b(?:and|then|both|all|each|every|compare)\b|对比|比较|比价|汇总|多项|[两二三四五六七八九十2-9]\s*(?:个|项|条|次|件|份|家|款)""")
    private val navigation = pattern("""^(?:请|帮我|先){0,3}(?:打开|进入|启动|open\s+)([^，,。；;\n]{1,32}?)(?:，|,|。|然后|并|\s+and\s+|(?=查看|查询|看看|检查))\s*""")
    private val unclear = pattern(
        """失败|未完成|未成功|尚未|未到账|待确认|待处理|进行中|处理中|正在|加载中|已取消|取消中|重试|错误|异常|无需|无法|待发送|未发送|未支付|未领取|已过期|草稿|示例|样例|\b(?:pending|failed?|error|loading|retry|cancelled|not|draft|example)\b""")
    private val control = pattern(
        """(?:首页|我的|搜索|返回|确定|确认|完成|成功|操作成功|下一步|去完成|立即领取|领取|签到|支付|发送|提交|保存|关闭|更多|详情|点击.*|查看.*|\b(?:ok|done|success|send|save|confirm|search|back|next|home)\b)""")
    private val writes = pattern(
        """输入|填写|编辑|修改|更改|设置为|改为|创建|新增|新建|开启|关闭|打开开关|添加|移除|清空|取消|授权|分享|转发|上传|安装|保存|收藏|关注|点赞|打卡|下载|订阅|切换|发布|购买|拨号|发送|发给|\b(?:add|edit|create|set|enable|disable|type|write|save|like|follow|share|download|install|cancel|change)\b""")
    private val query = pattern(
        """查看|看看|查询|查一下|查找|查明|检查|核对|读出|读取|显示|告诉我|搜索|搜一下|获取|是多少|多少钱|多少|什么|几点|几度|几级|几天|[？?]|\b(?:check|show|read|find|search|tell|what|how)\b""")
    private val filler = pattern("""请帮我|帮我|一下|现在|当前|今天|今日|我的|这个|本次|请|的|\b(?:please|the|my|is|of|in|today)\b|[\p{P}\s]""")
    private val value = pattern("""\d|已签收|已送达|已发货|运输中|派送中|已完成|已开启|已关闭|正常|可用|在线|离线|已连接|未连接|已启用|已停用|\b(?:delivered|online|offline|enabled|disabled)\b""")
    private val price = pattern("""价格|售价|价钱|价格是多少|多少钱|price|cost""")
    private val order = pattern("""快递|物流|包裹|配送|订单状态""")
    private val shipment = pattern("""已签收|已送达|已发货|运输中|派送中|已揽收""")

    // A single generic toast cannot prove the recipient, amount, or content of
    // a transaction. Only narrowly identified one-step state changes qualify.
    enum class Change(val intent: Regex, val receipt: Regex) {
        CHECK_IN(pattern("签到|打卡|check[ -]?in"), pattern("签到成功|打卡成功|已签到|已打卡|checked in")),
        CLAIM(pattern("领取|领奖|claim"), pattern("领取成功|领奖成功|已领取|已领奖|claimed")),
        SAVE(pattern("保存|save"), pattern("保存成功|已保存|saved")),
        FAVORITE(pattern("收藏|favorite"), pattern("收藏成功|已收藏|added to favorites")),
        CART(pattern("加入购物车|加购|add to cart"), pattern("加入购物车成功|已加入购物车|加购成功|added to cart")),
    }

    private val negation = pattern("""不要|禁止|不用|无需|别|不许|取消|失败|未成功|待确认|未完成|如果|说明|\b(?:never|not|without|failed|pending)\b""")
    private val trigger = pattern("""^(?:立即|去|点击|确认|今日|每日|免费|一键|马上|现在|帮我|请|完成|进行|本次|任务|奖励|商品|当前|此|这个|该|\s|[。，!！]|please\b|now\b){0,32}$""")

    /** Remember only the action kind, never the snapshot, a draft or an OCR transcript. */
    fun change(before: UiSnapshot, target: UiElement): Change? {
        if (target.editable || negation.containsMatchIn(target.label)) return null
        val action = Change.entries.singleOrNull { it.intent.containsMatchIn(target.label) } ?: return null
        if (!trigger.matches(action.intent.replace(target.label, ""))) return null
        if (before.elements.any { action.receipt.containsMatchIn(it.displayName) } ||
            action.receipt.containsMatchIn(before.ocrSummary)) return null
        return action
    }

    private fun compact(text: String) = filler.replace(text, "").lowercase()

    private fun readResult(goal: String, quote: String, row: String): Boolean {
        if (!query.containsMatchIn(goal)) return false
        val target = query.replace(goal, "")
        fun relevant(kind: Regex) = compact(kind.replace(target, "")) in compact(row)
        return when {
            price.containsMatchIn(goal) || TaskEvidence.requiresQuote(goal) ->
                TaskEvidence.quoteSupported(quote, row) && relevant(price)
            order.containsMatchIn(goal) -> shipment.containsMatchIn(quote) && relevant(order)
            else -> {
                val key = compact(target)
                key.length >= 2 && key in compact(row) && compact(quote) != key &&
                    (value.containsMatchIn(quote) || quote.contains('：') || quote.contains(':'))
            }
        }
    }

    // Keep names intact. Normalize only spelling variants used by the supported question grammar.
    private val spelling = "請幫問讀虛擬螢機開時鐘間點幾現氣溫雲陰號設這個當詢檢顯說訴麼樣臺謝過裡裝體統變動無寫與對報覽僅從進啟塊煩嗎東暫廣歷舊緩數據".zip(
        "请帮问读虚拟荧机开时钟间点几现气温云阴号设这个当询检显说诉么样台谢过里装体统变动无写与对报览仅从进启块烦吗东暂广历旧缓数据"
    ).toMap()
    private val spaces = Regex("""[\p{Zs} ]+""")
    private fun normalized(text: String) = spaces.replace(buildString {
        for (c in text) append(when (c) {
            '，' -> ','
            '：' -> ':'
            '？' -> '?'
            '’' -> '\''
            in '０'..'９' -> '0' + (c - '０')
            else -> spelling[c] ?: c
        })
    }, " ").trim().lowercase()

    private val sensitive = pattern(
        """验证码|驗證碼|密码|密碼|密钥|密鑰|私钥|私鑰|卡号|身份证|付款码|安全码|已隐藏|已本机脱敏|[0-9]{6,}|@|https?://|\b(?:otp|pin|password|passcode|verification code|security code|cvv|api key)\b""")
    private val unusable = pattern(
        """广告|廣告|赞助|贊助|推荐|推广|历史|上次|之前|旧版|過期|过期|昨天|昨日|明天|明日|模板|示例|提示|暂无|没有结果|找不到|未找到|无结果|无数据|空状态|缓存|猜测|可能|預計|预计|闹钟|鬧钟|倒计时|计时器|提醒|\b(?:ad|ads|advertisement|sponsored|promoted|sample|hint|cached|old|previous|yesterday|tomorrow|alarm|timer|countdown|last|no results?|no data|empty|unavailable)\b""")
    private val ambiguous = pattern(
        """[、,；;\n&+/|]|或者|还是|還是|顺便|順便|再查|并|並|比較|也要|若|尝试|試著|開啟|启用|停用|設為|改成|调成|调整|點擊|点击|登[录入]|更新|升[级級]|更動|修改|下載|發送|傳送|刪除|提交|儲存|購買|轉帳|轉賬|支付|發佈|發表|\b(?:or|also|plus|if|maybe|try|tap|click|toggle|update|upgrade|switch|turn|start|stop|reset|log in)\b""")
    private val clock = pattern("""时间|几点(?:几分|钟)?|时刻|\btime\b""")
    private val weather = pattern("""天气|气温|温度|几度|\b(?:weather|temperature)\b""")
    private val version = pattern("""版本(?:号码?)?|\bversion(?: number)?\b""")
    private val androidTarget = pattern("""(?:android|安卓)(?:\s*系统)?""")
    private val androidVersion = pattern("""(?:android|安卓)\s*(?:系统\s*)?(?:版本号?|version(?: number)?)""")
    private const val H12 = """(?:0?[1-9]|1[0-2])"""
    private const val H24 = """(?:[01]?\d|2[0-3])"""
    private const val MINUTES = """(?::[0-5]\d(?::[0-5]\d)?|\s*点\s*(?:半|[0-5]?\d\s*分|整))"""
    private val clockValue = pattern(
        """(?<![\d:])(?:(?:上午|下午|早上|晚上|中午|凌晨|[ap]\.?m\.?)\s*$H12$MINUTES|$H12$MINUTES\s*[ap]\.?m\.?|$H24$MINUTES)(?![\d:])""")
    private val dotted = pattern("""(?<![\d.])v?\d{1,4}(?:\.\d{1,4}){1,4}(?![\d.])""")
    private val major = Regex("""(?<![\d.])1[0-7](?![\d.])""")
    private val temperature = pattern("""(?<![\d.])[+-]?\d{1,2}(?:\.\d)?\s*(?:°\s*[cf]?|℃|℉|度)""")
    private val sky = pattern(
        """晴天?|多云|阴天?|有雨|小雨|中雨|暴雨|大雨|阵雨|下雨|下雪|小雪|大雪|\b(?:sunny|clear|(?:partly )?cloudy|rainy|snowy|overcast|showers)\b""")

    private val polite = pattern("""^(?:麻烦你?|请问|请你?|能否|帮我|可以帮我|能帮我|帮忙|(?:can|could|would) you\b|please\b|just\b)\s*""")
    private val device = pattern(
        """^(?:请?(?:在|用|使用|通过)?(?:这台)?(?:手机的?)?(?:第[一二三四1-4][个块号]?)?虚拟(?:屏幕?|荧幕|显示屏)(?:\s*#?[一二三四1-4]号?)?\s*(?:上|中|里|内)?来?|(?:on|in|using|use) (?:the |my )?virtual (?:screen|display)(?: #?[1-4])?\b)\s*[,:]?\s*""")
    private val readOnly = """(?:只读|仅读取|仅查看|只查看|(?:只读)?不(?:要)?(?:修改|更改|改变|更动)(?:任何)?(?:设置|内容|东西)?|不要做任何修改|read[ -]only|(?:do not|don't) change (?:any settings|anything))"""
    private val leadingConstraint = pattern("""^$readOnly\s*[,：:]\s*""")
    private val trailingConstraint = pattern("""\s*[,。]\s*$readOnly$""")
    private val ending = pattern("""(?:谢谢|谢谢你|吧|呢|啊|呀|吗|了|please\b|thanks\b)$""")
    private val verb = pattern(
        """^(?:(?:只|仅)?(?:查看|看看|看一下|看下|查询|查一下|查下|查查|查找|查明|检查|核对|读取|读出|告诉我|显示|获取|报一下|查|看)|what(?:'s| is)?\b|how(?:'s| is)\b|(?:tell|show) me\b|(?:check|read|find|look up|show)\b)\s*(?:一下)?\s*""")
    private val suffix = pattern("""(?:是多少|是多少度|是什么|是多少号|是什么版本|怎么样|如何|为多少|多少度|多少|是什么时间|是|what|like|is it)$""")
    private val qualifier = pattern(
        """^(?:现在|当前|今日|今天|目前|本机|(?:我的|这台|这部)?手机上?|设备|系统|的|是|(?:the|my|current|phone's|device's|today|now|in|of|for|on|is it|is|it|right now)\b)\s*|\s*(?:现在|当前|今日|今天|目前|的|\b(?:today|right now|now|is it|it|on my phone|on my device))$""")
    private val tool = pattern(
        """^(?:打开|进入|启动|open\s+(?:the )?)(?:手机(?:的)?)?(时钟|设置|设定|系统设置|天气|clock|settings|weather)(?:应用|app)?\s*(?:,|。|然后|并|and\b|(?=查|看|读|告诉我|检))\s*""")
    private val weatherLike = pattern("""^what(?:'s| is) the weather like(?= in | today| now|$)""")

    private fun String.withoutEdges(regex: Regex): String {
        var result = trim()
        repeat(6) {
            val next = regex.replace(result, "").trim()
            if (result == next) return result
            result = next
        }
        return result
    }

    private fun cleanSubject(text: String) = spaces.replace(text.trim(' ', ':'), " ").withoutEdges(qualifier)

    /** Match one typed value in the proposed node, and account for its entire row.
     * A numeric fragment, a neighboring unrelated metric or a second city is insufficient. */
    private fun typedRead(goal: String, quote: String, row: String): Boolean {
        var request = goal.trimEnd('?', '。', '.', '!', '！', ' ').withoutEdges(ending)
            .withoutEdges(leadingConstraint).withoutEdges(trailingConstraint).withoutEdges(polite)
        request = device.replaceFirst(request, "").withoutEdges(polite).withoutEdges(leadingConstraint)
        val opened = tool.find(request)
        request = request.drop(opened?.value?.length ?: 0).withoutEdges(polite)
        request = weatherLike.replaceFirst(request, "what is the weather")
        if (request.isBlank() || compound.containsMatchIn(request) || ambiguous.containsMatchIn(request) ||
            negation.containsMatchIn(request) || writes.containsMatchIn(request) || ExecutionPolicy.risky(request) ||
            unusable.containsMatchIn(request) || !(" $row ".contains(" $quote "))) return false
        val kind = listOf(clock, weather, version).singleOrNull { it.containsMatchIn(request) } ?: return false
        if (opened != null && opened.groupValues[1] !in when (kind) {
            clock -> setOf("时钟", "clock")
            weather -> setOf("天气", "weather")
            else -> setOf("设置", "设定", "系统设置", "settings")
        }) return false
        if (!verb.containsMatchIn(request) && !query.containsMatchIn(request) &&
            !suffix.containsMatchIn(request) && '?' !in goal) return false
        val question = request.withoutEdges(verb).withoutEdges(suffix)
        val target = cleanSubject(kind.replace(question, " "))
        if (target.length > 48 || target.isNotEmpty() && !target.matches(subject)) return false

        fun proof(number: Regex): String? {
            val hit = number.findAll(row).singleOrNull() ?: return null
            if (number.findAll(quote).singleOrNull()?.value?.trim() != hit.value.trim()) return null
            return row.replaceRange(hit.range, " ")
        }
        return when (kind) {
            clock -> {
                val context = proof(clockValue) ?: return false
                cleanSubject(clock.replace(context, " ")) == target
            }
            version -> {
                if (androidTarget.matches(target)) {
                    val context = proof(major) ?: return false
                    androidVersion.matches(context.trim(' ', ':'))
                } else {
                    val context = proof(dotted) ?: return false
                    version.containsMatchIn(context) && cleanSubject(version.replace(context, " ")) == target
                }
            }
            else -> {
                val degrees = temperature.findAll(row).toList()
                val conditions = sky.findAll(row).toList()
                if (degrees.size > 1 || conditions.size > 1) return false
                val temperatureRequired = weather.findAll(request).any { it.value !in setOf("天气", "weather") }
                if (proof(temperature) == null && (temperatureRequired || proof(sky) == null)) return false
                val context = weather.replace(temperature.replace(sky.replace(row, " "), " "), " ")
                cleanSubject(context) == target
            }
        }
    }

    private val subject = Regex("""[\p{L}][\p{L}0-9'. -]*""")

    fun evaluate(goal: String, node: UiElement, quote: String, row: String, change: Change?): Verdict {
        if (quote.length !in 2..80 || quote.any(Char::isISOControl) || quote != node.label.trim() ||
            node.editable || node.checkable || node.scrollable || control.matches(quote) ||
            unclear.containsMatchIn(quote) || "[已隐藏]" in quote || "已本机脱敏" in quote) return missing
        if (row.length > 1024 || sensitive.containsMatchIn(normalized(quote))) return missing
        val normalizedRow = normalized(row)
        if (sensitive.containsMatchIn(normalizedRow)) return missing
        val partial = Verdict(false, "画面可见「$quote」，尚不足以核验全部要求，勿重复操作。")
        if (goal.isBlank() || goal.length > 2000 || CompletionCoverage.items(goal).isNotEmpty()) return partial
        val normalizedGoal = normalized(goal)
        if (unusable.containsMatchIn(normalizedRow) || unclear.containsMatchIn(normalizedRow)) return partial
        val readable = node.enabled && !(node.clickable && !node.fromOcr &&
            (node.role in setOf("button", "btn") || node.className.endsWith("Button"))) &&
            !ExecutionPolicy.risky(quote) && !writes.containsMatchIn(quote)
        if (listOf(clock, version, weather).any { it.containsMatchIn(normalizedGoal) }) {
            if (!readable || ExecutionPolicy.risky(normalizedRow) || writes.containsMatchIn(normalizedRow) ||
                sensitive.containsMatchIn(normalizedGoal) ||
                !typedRead(normalizedGoal, normalized(quote), normalizedRow)) return partial
            return Verdict(true, "已核对结果「$quote」。")
        }
        val request = goal.trim()
        val prefix = navigation.find(request)
        if (prefix != null) {
            val destination = prefix.groupValues[1]
            if (compound.containsMatchIn(destination) || writes.containsMatchIn(destination) ||
                ExecutionPolicy.risky(destination) || query.containsMatchIn(destination)) return partial
        }
        val requested = request.drop(prefix?.value?.length ?: 0)
        if (compound.containsMatchIn(requested) || negation.containsMatchIn(requested) ||
            requested.any { it in "，," }) return partial
        val changes = Change.entries.filter { it.intent.containsMatchIn(requested) }
        val proven = when {
            changes.isNotEmpty() -> change != null && changes.singleOrNull() == change &&
                trigger.matches(change.intent.replace(requested, "")) &&
                change.receipt.matches(quote.removePrefix("今日").removeSuffix("！").removeSuffix("!"))
            ExecutionPolicy.risky(requested) || writes.containsMatchIn(requested) -> false
            else -> readable && readResult(requested, quote, row)
        }
        return if (proven) Verdict(true, "已核对结果「$quote」。") else partial
    }
}
