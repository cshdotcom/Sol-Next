// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.bridge.MobileQqLevel
import ai.sol.next.core.agent.ClickOriginProof
import ai.sol.next.core.agent.UiElement
import ai.sol.next.core.agent.UiSnapshot
import kotlin.math.abs

/** Per dispatch, in memory only. A page verdict never depends on a model's reply or notes. */
internal class VirtualQqEvidence(
    val display: Int,
    scope: MobileQqLevel.Intent,
    goal: String,
) {
    companion object {
        const val PKG = "com.tencent.mobileqq"
        const val LOST = "原 QQ 窗口、账号验证状态或控制权已变化，请重新核对。"
        private val header = Regex("""^(?:我的|个人|当前)?(?:QQ)?(?:等级(?:中心|详情|加速|任务|特权|加速任务|加速中心|成长)?|活跃天数|升级加速|升级任务)(?:页)?(?:[:：]?(?:LV\.?)?\d{1,3}级?)?$""", RegexOption.IGNORE_CASE)
        private val wrong = Regex("""群(?:聊|成员)?等级|会员等级|好友等级|游戏等级|亲密度|QQ音乐|等级排行榜""")
        private val protect = Regex("""安全验证|身份验证|人机验证|验证码|账号异常|密码登录|重新登录|扫码登录|同意并登录|^登录$|切换账号|更换账号|登录失效|滑块验证""")
        private val secret = Regex("""密码|口令|验证码|动态码|助记词|私钥|密钥|付款码|收款码|支付码|安全验证|人机验证|身份验证|扫码登录|滑块验证|password|passcode|passkey|verification[ _-]?code|captcha|one[ _-]?time[ _-]?(?:code|password)|\b(?:otp|pin|cvv|cvc)\b|private key|api[ _-]?key""", RegexOption.IGNORE_CASE)
        private val privateActivity = Regex("""(?i)chatpie|login|password|passcode|keyguard|captcha|credential|authenticator|troopchat|chatactivity|aioactivity|paymentactivity""")
        private val risky = Regex("""邀请|分享|发送|发消息|聊天|发言|发布|发表|评论|私信|转发|点赞|好友|关注|打赏|开通|购买|支付|续费|付费|付钱|下单|订单|授权|会员|充值|绑定|下载|安装|订阅|广告|领券|红包|抽奖|¥|￥|元/月|元/次|付款|扣款|同意|取消|删除|注销|切换|赠送|赠礼|外部|加群|加入群|拉人|助力|群聊|通话|视频聊天|手机号|上传|实名|转账|抽取|兑换|代币|金币|积分抵|付出|消耗|花费|扫码|抽卡|小程序|跳转|Q币|钻石|(?:\d+\.?\d*)元|vip|share|invite|send|post|pay|order|subscribe|purchase|authorize|download|install""", RegexOption.IGNORE_CASE)
        private val more = Regex("""^(?:展开(?:全部)?|加载更多|查看更多(?:任务)?|更多(?:免费|每日|等级|加速)?任务|全部任务|查看全部(?:任务)?|下一页|上一页|任务中心|今日加速|每日加速|成长任务|活跃任务|基础任务|免费任务|加速任务|加速明细|领取记录|加速记录)$""")
        private val end = Regex("""^(?:没有更多(?:任务)?了?|已到底(?:了|部)?|已经到底(?:了|部)?|已显示全部(?:任务)?|暂无更多(?:任务)?|到底了|列表到底了|没有更多内容了?)$""")
        private val navigation = Regex("""^(?:我的?|个人(?:资料|资料卡|主页|中心)|我的(?:资料|头像|主页|资料卡|QQ等级)|头像|个人头像|QQ头像|我的QQ头像|查看(?:我的)?(?:个人资料|QQ等级|等级)|返回|关闭|查看(?:详情|进度|任务)|今日任务|每日任务|任务列表|等级规则|(?:QQ)?等级(?:图标|标识|详情页)?|(?:等级)?加速详情|LV\.?\d{1,3}|\d{1,3}级)$""",RegexOption.IGNORE_CASE)
        private val claim = Regex("""^(?:立即|免费|去|可|点击|马上)?领(?:取|奖)(?:奖励|加速|活跃天数|加速天数|今日奖励)?$""")
        private val perform = Regex("""^(?:去完成|去做任务|去看看|去浏览|去打卡|去签到|立即签到|签到|打卡|去体验|去参与|立即完成|去阅读|去观看|去看看|去听歌|去听音乐|去访问|去运动|去走路|去查看|去使用|去点亮|去看视频|去逛逛|立即打卡|去做)$""")
        private val taskName = Regex("""签到|打卡|在线|活跃|浏览|登录|阅读|观看|使用|体验|停留|完成任务|日常任务|每日任务|今日任务|加速任务|奖励|领加速|升级任务|任务[一二三四五六七八九十\d]|听歌|听音乐|运动|走路|访问|发表|分享|邀请|消息|分钟""")
        private val pending = Regex("""未完成|去完成|待完成|去签到|去浏览|去打卡|去做任务|去参与|进行中|剩余\d+秒|倒计时|待到账|未到账|到账中|待更新|待同步|已点击|明日到账|失败|审核中|还需|未达成|未签到|未完成领取|未成功|稍后到账|未打卡|未达标|未完成|未满足|生效中|待生效|领取中|等待发放|待发放|发放中|未解锁|已过期|未开始""")
        private val claimed = Regex("""已领取(?:奖励|加速天数|活跃天数)?|已领奖|领取成功|已到账|奖励已领(?!取|完|光|空|尽)""")
        private val ready = Regex("""待领取|未领取|可领取|立即领取|(?<!已)领取奖励|去领取|待领奖|未领奖|可领奖""")
        private val done = Regex("""已完成|已达成|已签到|已打卡|签到成功|打卡成功|任务完成(?!度|条件|情况|进度)""")
        private val total = Regex("""(?:(?:今日|今天|每日)?(?:任务|加速任务|等级任务|奖励)(?:进度)?(?:已完成)?[:：]?)(\d{1,2})[/／](\d{1,2})""")
        private val fraction = Regex("""(\d{1,4})[/／](\d{1,4})""")
        private val metric = Regex("""(?:我的|当前|QQ)?等级[:：]?(?:LV\.?)?\d{1,3}(?:级)?(?!\d)|(?:LV\.?\d{1,3}|\d{1,3}级)(?!\d)|(?:累计|今日|当前)?(?:活跃天数|加速|累计活跃|还差|还需)[:：+]?\d{1,5}(?:\.\d{1,3})?天""", RegexOption.IGNORE_CASE)
        private val all = Regex("""^(?:今日|今天)?(?:等级|加速)?(?:任务|奖励)?(?:已?全部|均已|都已)(?:已)?(?:完成|达成|领取|领奖|到账)$""")
        private val selectors = listOf("签到","打卡","浏览","阅读","观看","在线","走路","听歌","听音乐","运动","访问","看视频","登录","体验","使用","活跃","停留","点亮","走步","装扮","成长","加速卡","连续登录","安全中心")
        private val stateSuffix = Regex("""(?:去)?领取$|(?:去)?完成$|[+.:：·，,()（）]|[0-9]+(?:天|秒)$""")
        private val excluded = Regex("""不要|禁止|不许|不用|无需|跳过|排除|不做|不领|不再|别|勿""")
        private val separate = Regex("""[，。；,;！!\n]|然后|但|并且?""")
        private val fullList = Regex("""全套|全部|所有|全量|一整套|都做|都领""")
        private val listQuestion = Regex("""还差|还剩|剩余|哪些|还有什么|未完成|没完成|没做|未做|未领|待领|清[单單]|列表|列出|逐项""")
        private val currentPage = Regex("""可[见見]|当前(?:显示|屏|画面|页)|[这這]一?[屏页]|本[屏页]|(?:别|勿|禁止|不(?:要|用|许)?|无需)(?:再|往下)?(?:翻|滚|滑|下拉|下滑)""")
        private val onlyClaim = Regex("""(?:只|仅)(?:要|用|需)?(?:去)?领""")
        // Match the whole request. A remaining object such as “纪念徽章” cannot mean every reward.
        private val requestWords = Regex(
            """QQ|扣扣|请|麻烦|帮我|替我|给我|我自己|把|将|我的|个人|今天|今日|目前|现在|每日|日常|免费|等级|升级|加速|任务|奖励|活跃天数|""" +
                """所有|全套|全部|全量|一整套|一个|一键|自主|自动|执行|继续|处理|完成|领取|领奖励|领奖|已经|顺便|一下|原任务|天数|""" +
                """(?:不要|不许|不准|禁止|不用|无需|跳过|排除|不再|不得|不|别|勿)(?:花钱|分享|付费|发消息|邀请|支付|授权|开通会员|转发|充值)?|任何|""" +
                """在|全|已|只|仅|需|要|用|新|再|里|中|的|都|能|可|也|先|去|做|完|领|了|掉|后|和|及|、""",
            RegexOption.IGNORE_CASE)
        private val selectorWords = Regex(selectors.sortedByDescending(String::length).joinToString("|"))
        private val dayPrefix = Regex("""^(?:今天|今日|每日|每天|日常)""")
        private val daySuffix = Regex("""(?:今天|今日|每日|任务|奖励)+$""")
        private val physical = Regex("""运动|走路|步数|步行|计步|走步|跑步|健走|骑行|锻炼|\d+步|健康数据|定位|步频|健身|跑公里|步伐|pedometer|step_count|fitness""",RegexOption.IGNORE_CASE)
        private val unresolved = Regex("""(?:领取|领奖|发放|操作|到账)?失败|待确认|待核实|待核验|待审核|待处理|确认中|核实中|处理中|撤销|撤回|撤消|取消|已?过期|失效|退回|作废|无效|未成功|未到账|到账中|待到账|领(?:取)?(?:完|光|空|尽)|已抢完|已发完|已售罄""")
        private val onlyPerform = Regex("""(?:只|仅)(?:要|用|需)?(?:去)?(?:做|完成|执行|签到|打卡)""")
        private val noClaim = Regex("""(?:不(?:要|再|用|许)?|禁止|勿|别|无需|跳过)(?:去|再|自动|帮我)?领""")
        private val noPerform = Regex("""(?:不(?:要|再|用|许)?|禁止|勿|别|无需|跳过)(?:去|再|自动|帮我)?(?:做|执行|完成)""")
        private val readonly = Regex("""只读|只看|只查|仅查|仅看|停止|暂停|停下|算了|取消|别动|不操作|别操作|不要操作|不要点击|不要动|不要点|先等等|等一下|[?？]""")
        private val taskAction = Regex("""做|完成|执行|处理|打卡|签到""")
        private val bonus = Regex("""[+]\d+(?:\.\d+)?天""")
        private val profile = Regex("""^(?:我的?|(?:我的|个人|QQ|我的QQ)?头像|(?:我的|个人)(?:资料卡?|主页|中心)|查看(?:我的)?个人资料|关闭|返回)$""")
        private val levelValue = Regex("""(?:等级|LV\.?)[：:]?\d|\d级""",RegexOption.IGNORE_CASE)
        private val transient = Regex("""待到账|未到账|到账中|待更新|待同步|倒计时|失败|审核中|稍后到账|明日到账|已点击|进行中|剩余\d+秒|生效中|待生效|领取中|等待发放|待发放|发放中|未解锁|已过期|未开始|\d+秒后|还需\d+秒|\d{1,2}:\d{2}""")
        private val standaloneProgress = Regex("""^(?:今日|今天|每日)?(?:已完成|完成进度|已领取|领取进度)[:：]?(\d{1,2})[/／](\d{1,2})$""")
        private val extraHeader = Regex("""^(?:我的|个人|今日|当前)?(?:QQ)?(?:等级成长中心|等级加速详情|等级加速页|等级成长任务|等级提升|活跃加速|活跃天数加速|等级加速明细|等级任务中心|QQ成长等级)$""", RegexOption.IGNORE_CASE)
        private val safePerform = Regex("""签到|打卡|浏览|阅读|观看|在线|听歌|听音乐|访问|看视频|停留|点亮|体验|使用""")
        private val privateText = Regex("""\d{6,}|@|https?://|www\.|昵称|会话|QQ号|账号|联系人|群聊|好友""", RegexOption.IGNORE_CASE)
        private const val TRAD = "級領獎勵務個網絡線動態帳號權驗證護開購買請頁讀簽錄點續費覽準還幾條達進體驗閱計時後會員累積轉發送關注遊戲認來換敗鐘簡單獲親密數樂圖標識實註銷廣告隱私頭資詳當躍聽運別與刪僅過無許擊閉碼機掃塊詞鑰綁載訂讚紅賬"
        private const val SIMP = "级领奖励务个网络线动态帐号权验证护开购买请页读签录点续费览准还几条达进体验阅计时后会员累计转发送关注游戏认来换败钟简单获亲密数乐图标识实注销广告隐私头资详当跃听运别与删仅过无许击闭码机扫块词钥绑载订赞红账"
        private fun clean(text: String) = buildString {
            for (c in text.take(512)) if (!c.isWhitespace() && c.category != CharCategory.FORMAT) {
                val i = TRAD.indexOf(c)
                append(if (i >= 0) SIMP[i] else if (c == '帳') '账' else c)
            }
        }.replace("帐号", "账号").replace("到帐", "到账").replace("瀏", "浏")
            .replace("視頻","视频").replace("獎","奖").replace("賺","赚").replace("兌","兑")
            .replace("幣","币").replace("贈","赠").replace("鐘","钟").replace("錢","钱")
            .replace('Ｑ','Q').replace('／','/').replace('幫','帮').replace('繼','继').replace('並','并')
            .replace('確','确').replace('檢','检').replace('銷','销').replace('審','审')
            .replace('騎','骑').replace('數','数').replace('盡','尽').replace('搶','抢')

        private fun unknownSelection(text: String) = separate.splitToSequence(text).any { clause ->
            clause.replace(selectorWords,"").replace(requestWords,"").isNotBlank()
        }
    }

    private enum class State(val label: String) {
        PENDING("待完成"), UNSETTLED("待核实"), DONE("已完成"), READY("待领取"), CLAIMED("已领取")
    }
    data class Verdict(val verified: Boolean, val summary: String)
    private val goalText = clean(goal)
    private var original = goal.trim()
    private var restrictedToInspection = (scope.perform || scope.claim) &&
        (goal.length > 512 || unknownSelection(goalText))
    private var scope = if (restrictedToInspection) MobileQqLevel.Intent(false,false) else scope
    private val taskQuery = Regex("任务|奖励|领取|签到|打卡|进度").containsMatchIn(goalText)
    private fun names(text: String): Set<String> {
        val target = text.replace("使用QQ","QQ",ignoreCase=true).replace("活跃天数","")
        return selectors.filterTo(mutableSetOf()) { it in target && (it != "登录" || "连续登录" !in target) }
    }
    private val clauses = separate.split(goalText)
    private val exclusions = clauses.filter(excluded::containsMatchIn).flatMapTo(mutableSetOf(),::names)
    private val whole = fullList.containsMatchIn(goalText)
    private var requested = if (whole) emptySet() else names(goalText) - exclusions
    // Decide how much evidence a question needs independently of action/claim privileges.
    private var visibleOnly = currentPage.containsMatchIn(goalText)
    private val listQuestionAsked = taskQuery && !visibleOnly && requested.isEmpty() &&
        (whole || listQuestion.containsMatchIn(goalText))
    private var scanPermitted = !scope.perform && !scope.claim && !restrictedToInspection &&
        listQuestionAsked && "任务" in goalText && exclusions.isEmpty() && goal.length <= 512
    private val claimNames = clauses.filter { '领' in it && !excluded.containsMatchIn(it) && !fullList.containsMatchIn(it) }
        .flatMapTo(mutableSetOf(),::names)
    private val performNames = clauses.filter { taskAction.containsMatchIn(it.substringBefore("领")) && !excluded.containsMatchIn(it) &&
        !fullList.containsMatchIn(it) && !onlyClaim.containsMatchIn(it) }.flatMapTo(mutableSetOf(),::names)
    private val needsDays = "活跃天数" in goalText || "还差几天" in goalText
    private val needsLevel = "几级" in goalText || "多少级" in goalText || (!needsDays && !taskQuery && "等级" in goalText && "加速" !in goalText)
    private val readOnly get() = !scope.perform && !scope.claim
    private val claimOnly get() = !scope.perform && scope.claim
    private fun included(key: String) = exclusions.none { it in key } &&
        (requested.isEmpty() || requested.any { it in key })
    private fun mayPerform(key: String) = scope.perform && (performNames.isEmpty() || performNames.any { it in key })
    private fun mayClaim(key: String) = scope.claim && (claimNames.isEmpty() || claimNames.any { it in key })
    private data class Progress(val completed: Int, val total: Int) {
        fun advancedFrom(prior: Progress?) = prior != null && total == prior.total &&
            completed > prior.completed && completed < total
        override fun toString() = "$completed/$total"
    }
    private data class Row(
        val key: String, val state: State, val risky: Boolean, val waiting: Boolean,
        val controls: List<Int>, val progress: Progress?, val action: Int?,
    )
    private data class Page(
        val entries: List<Row>, val metrics: List<String>, val complete: Boolean,
        val ambiguous: Boolean, val atEnd: Boolean, val tally: String?,
    )
    private val seen = linkedMapOf<String,State>()
    private val cardKeys = mutableSetOf<String>()
    private val regressed = mutableSetOf<String>()
    private val attempted = mutableMapOf<Pair<String,Boolean>,Progress?>()
    private val lastIds = mutableSetOf<Long>()
    private var latest: Page? = null
    private var origin: UiSnapshot? = null
    private var allowed = emptyMap<Int,Pair<String,Boolean>?>()
    private var blocked = false
    private var expected: Int? = null
    private var taskProgress: Progress? = null
    private var rowsBeforeScroll: Int? = 0
    private var listedComplete = false
    private var visualFallback = false
    private var conflict = false
    private data class Window(val activity: String, val width: Int, val height: Int)
    private fun window(s: UiSnapshot) = Window(s.activity,s.widthPx,s.heightPx)
    private var scrolled: Window? = null
    private var listWindow: Window? = null

    /** Each continuation carries the original request and a new line of user guidance.
     * An instruction can remove selectors or privileges, never restore them. */
    @Synchronized fun restrict(goal: String) {
        val next = goal.trim()
        if (next == original) return
        scanPermitted = false
        resetEvidence()
        val delta = next.removePrefix(original + "\n")
        visibleOnly = visibleOnly || currentPage.containsMatchIn(clean(delta))
        val appendOnly = delta != next && delta.length in 1..512
        original = next
        fun inspectOnly() {
            restrictedToInspection = true
            scope = MobileQqLevel.Intent(false, false)
        }
        if (!appendOnly || readOnly) {
            if (!readOnly) inspectOnly()
            return
        }
        val guidance = clean(delta)
        val denied = separate.split(guidance).filter(excluded::containsMatchIn)
        val negative = denied.flatMapTo(mutableSetOf(),::names)
        val positive = names(guidance) - negative
        if (readonly.containsMatchIn(guidance) || guidance.isBlank() || unknownSelection(guidance)) return inspectOnly()
        val global = separate.split(guidance).filter { names(it).isEmpty() }
        val stopClaim = global.any(noClaim::containsMatchIn) || onlyPerform.containsMatchIn(guidance) &&
            '领' !in guidance
        val stopPerform = global.any(noPerform::containsMatchIn) || onlyClaim.containsMatchIn(guidance)
        if (!stopClaim && !stopPerform && positive.isEmpty() && negative.isEmpty() &&
            guidance !in listOf("继续","继续做","继续执行","继续完成","继续原任务")) return inspectOnly()
        exclusions += negative
        if (positive.isNotEmpty()) {
            val narrower = (if (requested.isEmpty()) positive else requested.intersect(positive)) - exclusions
            if (narrower.isEmpty()) return inspectOnly()
            requested = narrower
        }
        scope = MobileQqLevel.Intent(scope.perform && !stopPerform, scope.claim && !stopClaim)
        if (readOnly) restrictedToInspection = true
    }

    fun matches(s: UiSnapshot?) = display > 0 && s != null && s.displayId == display && s.pkg == PKG &&
        s.snapshotId > 0L && s.widthPx > 0 && s.heightPx > 0

    private fun protectedText(value: String): Boolean {
        if (value.isEmpty()) return false
        if (secret.containsMatchIn(value) || protect.containsMatchIn(value)) return true
        return value.lineSequence().any { line ->
            val normalized = clean(line)
            secret.containsMatchIn(normalized) || protect.containsMatchIn(normalized)
        }
    }

    @Synchronized fun observe(s: UiSnapshot?): Boolean {
        invalidate()
        if (blocked || !matches(s)) return false
        s!!
        if (privateActivity.containsMatchIn(s.activity)) {
            blocked = true
            return false
        }
        // Redaction must not hide a security prompt from the CLI's page guard.
        if (s.focusedInput?.isPassword == true || protectedText(s.focusedInput?.hint.orEmpty()) ||
            protectedText(s.ocrSummary) || s.elements.any { node ->
                protectedText(node.label) || protectedText(node.hint) ||
                    protectedText(node.value) || protectedText(node.resourceId)
            }) {
            blocked = true
            return false
        }
        val raw = s.elements.asSequence().filter { !it.editable && it.bounds.isValid }
            .take(320).map { it to clean(it.label.ifBlank { it.hint } + it.value.takeIf { v -> v != it.label }.orEmpty()) }
            .filter { it.second.isNotBlank() }.toList()
        val ocr = s.ocrSummary.take(3500).lineSequence().map(::clean).filter(String::isNotBlank).take(80).toList()
        val texts = raw.map { it.second } + ocr
        if (texts.any(protect::containsMatchIn)) {
            blocked = true
            return false
        }
        if (lastIds.size >= 4096 || !lastIds.add(s.snapshotId)) return false
        val inbox = texts.any { it == "消息" || it == "联系人" || it == "聯絡人" || it == "最近会话" }
        val wrongPage = inbox || texts.any(wrong::containsMatchIn)
        val direct = texts.any { header.matches(it) || extraHeader.matches(it) }
        val afterScroll = scrolled == window(s)
        val continuation = !wrongPage && !direct && afterScroll && texts.any(taskName::containsMatchIn)
        if (!continuation) scrolled = null
        val isLevel = !wrongPage && (direct || continuation)
        if (isLevel) {
            if (listWindow != null && listWindow != window(s)) resetEvidence()
            listWindow = window(s)
        } else if (readOnly && listWindow != null) resetEvidence()
        visualFallback = !wrongPage && (isLevel || texts.isEmpty() ||
            s.elements.any { it.className.endsWith("WebView") || it.label == "WebView" })
        val counts = s.elements.groupingBy { it.id }.eachCount()
        val visible = mutableSetOf<Int>()
        fun visible(el: UiElement) = el.id > 0 && counts[el.id] == 1 &&
            !privateText.containsMatchIn(el.label) && !privateText.containsMatchIn(el.hint) &&
            !privateText.containsMatchIn(el.value)
        val truncated = s.elements.size > 320 || s.ocrSummary.length > 3500 ||
            s.elements.any { it.label.length + it.hint.length + it.value.length + it.resourceId.length > 512 }
        val warnings = s.elements.filter {
            it.bounds.isValid && risky.containsMatchIn(clean(it.label + it.hint + it.value + it.resourceId))
        }
        fun nearWarning(el: UiElement) = warnings.any { warning ->
            abs(warning.bounds.centerY - el.bounds.centerY) <= 40 &&
                warning.bounds.top < el.bounds.bottom && warning.bounds.bottom > el.bounds.top
        }
        fun safe(el: UiElement) = !truncated && visible(el) && el.enabled && !el.checkable && (el.clickable || el.fromOcr) &&
            (!el.fromOcr || el.bounds.area <= 100_000) &&
            !nearWarning(el)
        val buttons = mutableMapOf<Int,Pair<String,Boolean>?>()
        for ((el, label) in raw) {
            val nav = navigation.matches(label) || header.matches(label) || extraHeader.matches(label) ||
                isLevel && more.matches(label)
            if (isLevel && visible(el) && (nav || metric.matches(label) || total.matches(label) ||
                    all.matches(label) || end.matches(label) || standaloneProgress.matches(label))) visible += el.id
            if (nav && !(readOnly && visibleOnly && isLevel && more.matches(label)) &&
                safe(el) && (isLevel || profile.matches(label) || !wrongPage && levelValue.containsMatchIn(label)) &&
                (!inbox || label in setOf("我","我的","我的头像","个人头像","我的QQ头像","QQ头像"))) {
                buttons[el.id] = null
                visible += el.id
            }
        }
        allowed = buttons
        origin = s.copy(elements = raw.map { it.first }.filter { it.id in visible },
            imageBase64 = null, ocrSummary = "", qrCodes = emptyList(), focusedInput = null)
        if (!isLevel) return true
        val rows = mutableListOf<Row>()
        val facts = mutableSetOf<String>()
        var count: Int? = null
        var ambiguous = truncated
        var complete = false
        var tallyText: String? = null
        val atEnd = texts.any(end::matches)
        val parents = mutableMapOf<Int,Int>()
        fun titleOf(text: String) = text.replace(unresolved,"").replace(transient,"").replace(pending,"")
            .replace(claimed,"").replace(ready,"").replace(done,"").replace(fraction,"")
            .replace(bonus,"").replace(stateSuffix,"").trim().take(80)
        fun inspect(line: String, controls: List<Pair<UiElement,String>>, card: Boolean = false) {
            if (line.isBlank()) return
            if (line.length > 180) {
                if (controls.any { claim.matches(it.second) || perform.matches(it.second) }) ambiguous = true
                return
            }
            val rowRisk = risky.containsMatchIn(line) || controls.any { nearWarning(it.first) }
            if (rowRisk) controls.forEach { buttons.remove(it.first.id) }
            metric.findAll(line).forEach { facts.add(it.value) }
            val tally = total.matchEntire(line) ?: standaloneProgress.matchEntire(line)
            if (tally != null) {
                val n = tally.groupValues[2].toInt()
                val completed = tally.groupValues[1].toInt()
                if (n == 0 || completed > n || count != null && count != n ||
                    tallyText != null && tallyText != tally.groupValues[1] + "/" + n) ambiguous = true
                count = n
                tallyText = tally.groupValues[1] + "/" + n
                controls.filter { visible(it.first) }.forEach { visible += it.first.id }
                listedComplete = completed == n && n > 0
                if (readOnly && !visibleOnly && "任务" in line) {
                    val progress = Progress(completed,n)
                    if (taskProgress != null && taskProgress != progress) conflict = true
                    taskProgress = progress
                } else if (readOnly && taskProgress != null && ("奖励" in line || "领取" in line)) conflict = true
                return
            }
            if (all.matches(line)) {
                complete = true
                return
            }
            val fractions = fraction.findAll(line).toList()
            val invalid = fractions.size > 1 || fractions.any { it.groupValues[2].toInt() == 0 ||
                it.groupValues[1].toInt() > it.groupValues[2].toInt() }
            val unfinished = fractions.any { it.groupValues[1].toInt() < it.groupValues[2].toInt() }
            val inconclusive = unresolved.containsMatchIn(line)
            val waiting = inconclusive || transient.containsMatchIn(line)
            val progress = fractions.singleOrNull()?.let { Progress(it.groupValues[1].toInt(),it.groupValues[2].toInt()) }
            val actions = controls.filterIndexed { index, (_,label) ->
                claim.matches(label) || perform.matches(label) && (index > 0 || label != "签到" && label != "打卡")
            }
            val hasDone = done.containsMatchIn(line)
            val hasClaimed = claimed.containsMatchIn(line)
            val hasPending = pending.containsMatchIn(line)
            val hasReady = ready.containsMatchIn(line) || actions.any { claim.matches(it.second) }
            val finalFraction = !invalid && progress != null && !unfinished
            val state = when {
                waiting || invalid -> State.UNSETTLED
                unfinished || hasPending -> State.PENDING
                hasClaimed -> State.CLAIMED
                hasReady -> State.READY
                hasDone || finalFraction -> State.DONE
                actions.isNotEmpty() -> State.PENDING
                else -> return
            }
            val titles = controls.filterNot { it in actions }.map { it.second }
            // A flat accessibility row can span two cards. Never transfer a control or a
            // completion label to a neighbouring task by concatenating their titles.
            if (titles.size > 1 && titles.count { text ->
                    (taskName.containsMatchIn(text) || selectorWords.containsMatchIn(text)) &&
                        titleOf(text).let { taskName.containsMatchIn(it) || selectorWords.containsMatchIn(it) }
                } > 1) {
                ambiguous = true
                controls.forEach { buttons.remove(it.first.id) }
                return
            }
            val stripped = titleOf(if (controls.isEmpty()) line else titles.distinct().joinToString(""))
            val key = stripped.replace(dayPrefix,"").replace(daySuffix,"")
                .takeIf(selectorWords::containsMatchIn) ?: stripped
            if (!taskName.containsMatchIn(key) && selectors.none { it in key }) {
                if (state == State.PENDING || state == State.READY || state == State.UNSETTLED) ambiguous = true
                return
            }
            if (!included(key)) return
            if (!card && key in cardKeys) {
                ambiguous = true
                controls.forEach { buttons.remove(it.first.id) }
                return
            }
            val ids = controls.map { it.first }.filter(::visible).map { it.id }
            visible += ids
            // A navigation caption embedded in a task row cannot bypass the task policy.
            controls.forEach { buttons.remove(it.first.id) }
            val previous = seen[key]
            if (previous == State.CLAIMED && state != State.CLAIMED ||
                previous != null && previous != State.PENDING && previous != State.UNSETTLED && state == State.PENDING) {
                regressed += key
                conflict = true
            }
            val conflicting = key in regressed || invalid || actions.size > 1 || controls.any { counts[it.first.id] != 1 } ||
                (hasDone || hasClaimed || finalFraction) && (unfinished || hasPending ||
                    actions.any { perform.matches(it.second) && it.first.enabled }) ||
                hasClaimed && hasReady || hasReady && unfinished
            if (conflicting) ambiguous = true
            val action = actions.singleOrNull()
            val physicalActivity = physical.containsMatchIn(line) || controls.any { (el,_) ->
                physical.containsMatchIn(clean(el.hint + el.value + el.resourceId))
            }
            val manual = rowRisk || conflicting || ids.size < controls.size ||
                physicalActivity && (state != State.READY || !hasDone && !finalFraction) ||
                !safePerform.containsMatchIn(key) && state == State.PENDING
            if (card && !manual) {
                if (cardKeys.size >= 64 && key !in cardKeys) {
                    ambiguous = true
                    return
                }
                cardKeys += key
                for (id in ids) parents[id] = ids.first()
            }
            rows += Row(key, state, manual, waiting, ids, progress, action?.first?.id)
            if (manual || readOnly || waiting || action == null || !safe(action.first)) return
            val isClaim = claim.matches(action.second)
            if (isClaim && mayClaim(key) && state == State.READY ||
                !isClaim && mayPerform(key) && state == State.PENDING && !hasDone && !hasClaimed && !hasReady) {
                buttons[action.first.id] = key to isClaim
            }
        }
        // Build cards only from intact native siblings. Filtering an unsafe control must
        // never turn an incomplete parent into a trustworthy one.
        val tree = s.elements as? CliTreeElements
        val cells = if (tree != null && !truncated) raw.filter { visible(it.first) }.associateBy { it.first.id } else emptyMap()
        val groups = if (cells.isEmpty()) emptyMap() else tree!!.observedGroups(
            cells.mapValues { it.value.first }, cells.mapValues { it.value.second })
        val taskCards = mutableSetOf<Int>()
        for ((id, ids) in groups) if (id == ids.first()) {
            val labels = ids.map { cells.getValue(it).second }
            if (labels.none { header.matches(it) || total.matches(it) || standaloneProgress.matches(it) } &&
                labels.any { taskName.containsMatchIn(it) || selectorWords.containsMatchIn(it) } &&
                labels.any { perform.matches(it) || claim.matches(it) || pending.containsMatchIn(it) ||
                    done.containsMatchIn(it) || claimed.containsMatchIn(it) || ready.containsMatchIn(it) ||
                    fraction.containsMatchIn(it) }) taskCards.addAll(ids)
        }
        // Keep short rows separate. A completed neighbour must never validate a pending action.
        var y = -1000
        val row = mutableListOf<Pair<UiElement,String>>()
        fun flush() {
            if (row.isEmpty()) return
            row.sortBy { it.first.bounds.left }
            inspect(row.distinctBy { it.second }.joinToString("") { it.second },row)
            row.clear()
        }
        for (item in raw.sortedBy { it.first.bounds.centerY }) {
            if (item.first.id in taskCards) {
                val ids = groups.getValue(item.first.id)
                if (item.first.id == ids.first()) {
                    val siblings = ids.map(cells::getValue)
                    inspect(siblings.joinToString("") { it.second }, siblings, card = true)
                }
                continue
            }
            if (abs(item.first.bounds.centerY - y) > 12) {
                flush()
                y = item.first.bounds.centerY
            }
            row.add(item)
        }
        flush()
        if (rows.isEmpty() && !ambiguous) ocr.forEach { inspect(it,emptyList()) }
        if (continuation && rows.isEmpty()) {
            scrolled = null
            invalidate()
            return false
        }
        val duplicates = rows.groupingBy { it.key }.eachCount().filterValues { it > 1 }.keys
        if (duplicates.isNotEmpty()) {
            ambiguous = true
            conflict = true
            buttons.entries.removeAll { it.value?.first in duplicates }
        }
        if (count != null && expected != null && count != expected) conflict = true
        // A live list can be replaced without a scroll (new tab, reload or recycled view).
        // With its progress header still visible, disjoint rows start a fresh observation.
        if (readOnly && !afterScroll && count != null && count == expected && !conflict &&
            rows.isNotEmpty() && seen.isNotEmpty() && rows.none { it.key in seen }) {
            conflict = true
            seen.clear()
            rowsBeforeScroll = 0
        }
        if (count != null) expected = count
        rows.forEach {
            if (it.key !in duplicates) {
                if (readOnly && !visibleOnly && it.key in seen && seen[it.key] != it.state) conflict = true
                if (seen.size < 64 || it.key in seen) seen[it.key] = it.state else conflict = true
            }
        }
        if (readOnly && !visibleOnly) {
            if (ambiguous || expected?.let { seen.size > it } == true) conflict = true
            taskProgress?.let { progress ->
                if (seen.values.count { it == State.DONE || it == State.CLAIMED } > progress.completed ||
                    seen.values.count { it == State.PENDING } > progress.total - progress.completed) conflict = true
            }
        }
        val exposed = raw.map { it.first }.filter { it.id in visible }
        val scoped = if (parents.isEmpty()) exposed else CliTreeElements.attach(exposed,exposed.map { parents[it.id] ?: 0 })
        origin = origin?.copy(elements = scoped)
        latest = Page(rows, facts.take(5), complete, ambiguous, atEnd, tallyText)
        return true
    }

    @Synchronized fun scopedFrame(frame: UiSnapshot): UiSnapshot? {
        if (!observe(frame)) return null
        val visible = origin?.elements ?: return null
        return frame.copy(elements = visible, imageBase64 = null, ocrSummary = "", qrCodes = emptyList(),
            focusedInput = null, scrollableIds = frame.scrollableIds.filter { id -> visible.any { it.id == id } })
    }

    private fun current(frame: UiSnapshot): Boolean {
        val source = origin ?: return false
        return !blocked && matches(frame) && frame.snapshotId == source.snapshotId && frame.activity == source.activity &&
            frame.widthPx == source.widthPx && frame.heightPx == source.heightPx
    }

    private fun available(id: Int): Boolean {
        if (id !in allowed || blocked) return false
        val action = allowed[id] ?: return true
        if (action !in attempted) return true
        return !action.second && latest?.entries?.singleOrNull { it.action == id }
            ?.progress?.advancedFrom(attempted[action]) == true
    }

    private fun sameControl(frame: UiSnapshot, id: Int) =
        frame.elements.singleOrNull { it.id == id }?.let { node -> origin?.elements?.singleOrNull { it.id == id } == node } == true

    @Synchronized fun canClick(frame: UiSnapshot, id: Int): Boolean =
        current(frame) && available(id) && sameControl(frame,id) &&
            (allowed[id]?.first !in cardKeys || frame.elements === origin?.elements)

    @Synchronized fun allowClick(id: Int, proof: ClickOriginProof): Boolean {
        val source = origin ?: return false
        val target = source.elements.singleOrNull { it.id == id } ?: return false
        return proof.matches(source.snapshotId, display, PKG, source.activity, source.widthPx, source.heightPx, id, target) &&
            allowClick(id)
    }

    /** Only an observed, successfully scrolled list can continue without its header. */
    @Synchronized fun allowMove(action: String, id: Int?, proof: ClickOriginProof?): Boolean {
        val source = origin ?: return false
        if (blocked || action == "scroll" && readOnly && visibleOnly) return false
        if (action != "wait") {
            val target = id?.let { key -> source.elements.singleOrNull { it.id == key && it.scrollable && it.enabled }
                ?: return false }
            if (proof == null || !proof.matches(source.snapshotId,display,PKG,source.activity,
                    source.widthPx,source.heightPx,id,target)) return false
            scrolled = if (action == "scroll") {
                if (latest == null) return false
                rowsBeforeScroll = seen.size
                window(source)
            } else null
        }
        invalidate()
        return true
    }

    @Synchronized fun cancelScroll() {
        scrolled = null
        // An edge or a failed transport is not permission for another batch.
        if (readOnly) rowsBeforeScroll = null
    }

    /** A hint only. The driver must still obtain a fresh origin proof for each single scroll.
     * Re-reading a frame is harmless. After movement, a reordered or repeated page must stop. */
    @Synchronized fun canContinueReadOnlyScan(frame: UiSnapshot): Boolean {
        val page = latest ?: return false
        val total = taskProgress?.total ?: return false
        val prior = rowsBeforeScroll ?: return false
        if (!scanPermitted || !readOnly || !current(frame) || page.atEnd || page.ambiguous || conflict ||
            seen.size <= prior || seen.size >= total || page.entries.isEmpty()) return false
        val source = origin ?: return false
        if (source.elements == frame.elements) return page.entries.any { it.controls.isNotEmpty() }
        val controls = source.elements.associateBy { it.id }
        val shown = mutableSetOf<Int>()
        if (frame.elements.any { controls[it.id] != it || !shown.add(it.id) }) return false
        return page.entries.any { row -> row.controls.any(shown::contains) }
    }

    @Synchronized fun rowHint(frame: UiSnapshot): String {
        if (!current(frame)) return ""
        val page = latest ?: return ""
        val shown = frame.elements.mapTo(mutableSetOf()) { it.id }
        val steps = page.entries.mapNotNull { row ->
            if (row.controls.none(shown::contains)) return@mapNotNull null
            val id = row.action
            val status = when {
                row.waiting -> "待更新，稍后重读"
                row.state == State.CLAIMED -> "已领取"
                row.state == State.DONE -> "已完成"
                row.risky -> "需人工，跳过"
                id != null && id in shown && available(id) && sameControl(frame,id) -> if (row.state == State.READY) "可领#$id" else "可做#$id"
                (row.key to (row.state == State.READY)) in attempted -> "已操作，重读勿重放"
                row.state == State.READY -> "待领取"
                else -> "待完成"
            }
            val title = selectors.firstOrNull { it in row.key } ?: "任务"
            title + row.progress?.toString().orEmpty() + status
        }
        val scan = canContinueReadOnlyScan(frame)
        return buildList {
            if (scan) add("scan_available=true")
            page.tally?.let { add("进度$it") }
            if (readOnly && listQuestionAsked && !conflict) taskProgress?.let { add("已查看${seen.size}/${it.total}项") }
            addAll(steps.take(10))
            if (page.atEnd) add("已到页尾")
            else if (readOnly && visibleOnly) add("仅核对当前可见行")
            else if (readOnly && conflict) add("清单有冲突，停止翻页")
            else if (scan || !readOnly && expected?.let { seen.size < it } == true)
                add("仍有未核对行，可翻页")
        }.joinToString("，")
    }

    @Synchronized fun needsVisualProof() = visualFallback && !blocked && origin != null && latest?.entries.isNullOrEmpty() &&
        latest?.metrics.isNullOrEmpty()

    /** Consume a single observed target, including when the transport cannot return an acknowledgement. */
    @Synchronized fun allowClick(id: Int): Boolean {
        if (!available(id)) return false
        val action = allowed[id]
        if (action != null) attempted[action] = latest?.entries?.singleOrNull { it.action == id }?.progress
        scrolled = null
        invalidate()
        return true
    }

    @Synchronized fun invalidate() {
        visualFallback = false
        latest = null
        origin = null
        allowed = emptyMap()
    }

    @Synchronized fun resetEvidence() {
        invalidate()
        scrolled = null
        expected = null
        taskProgress = null
        rowsBeforeScroll = 0
        listWindow = null
        listedComplete = false
        seen.clear()
        cardKeys.clear()
        regressed.clear()
        conflict = false
        // Retain consumed actions and security refusals across changes of control.
    }

    @Synchronized fun verdict(frame: UiSnapshot?, owns: Boolean): Verdict {
        if (!owns || blocked || !matches(frame) || frame!!.snapshotId in lastIds || !observe(frame)) return Verdict(false, LOST)
        val page = latest ?: return Verdict(false, "尚未核对当前 QQ 个人等级页，请返回等级中心。")
        val observed = if (readOnly && visibleOnly) page.entries.associate { it.key to it.state } else seen
        val states = observed.values
        val receipt = buildList {
            if (page.metrics.isNotEmpty()) add(page.metrics.joinToString("、"))
            for (status in State.entries) {
                val n = states.count { it == status }
                if (n>0) add("${status.label} $n 项")
            }
            // Only fixed, non-identifying task descriptions may be included in a receipt.
            val items = observed.mapNotNull { (key,state) ->
                selectors.firstOrNull { it in key }?.let { it + state.label }
            }.distinct().take(12)
            if (items.isNotEmpty()) add(items.joinToString("、"))
        }.joinToString("，")
        val metricsOk = (!needsLevel || page.metrics.any(levelValue::containsMatchIn)) &&
            (!needsDays || page.metrics.any { "天" in it })
        val consistent = !conflict && !page.ambiguous
        if (readOnly && taskQuery) {
            val missing = requested.filter { name -> observed.keys.none { name in it } }
            val count = observed.size
            // A completion banner or a page footer does not identify the unseen tasks.
            val total = taskProgress?.total
            val needsList = !visibleOnly && (listQuestionAsked || requested.isEmpty() && total != null)
            val ok = !restrictedToInspection && metricsOk && consistent && page.entries.isNotEmpty() &&
                missing.isEmpty() && (!needsList || total == count)
            val detail = when {
                !consistent -> "清单或进度有冲突，无法确认完整结果。"
                missing.isNotEmpty() -> "尚未核对指定任务${missing.joinToString("、")}。"
                visibleOnly -> "仅核对当前可见的 $count 项。"
                requested.isNotEmpty() -> "已查看 $count 项指定任务。"
                !needsList -> "已观察到 $count 项。"
                total == null -> "已查看 $count 项，总数不明，无法确认是否列全。"
                count < total -> "已查看 $count/$total 项，尚有 ${total - count} 项未核对。"
                else -> "已查看 $count/$total 项。"
            }
            val heading = if (ok) "QQ 等级任务只读核验通过。" else "QQ 等级任务仍需核验。"
            return Verdict(ok, heading + detail + receipt)
        }
        val covered = when {
            requested.isNotEmpty() -> requested.all { name -> seen.keys.any { name in it } }
            expected != null -> expected == seen.size
            else -> page.complete
        }
        val ok = if (readOnly) {
            !restrictedToInspection && metricsOk && (!whole || covered && consistent) &&
                (page.metrics.isNotEmpty() || page.entries.isNotEmpty() && "加速" in goalText)
        } else {
            val relevant = page.entries.isNotEmpty() && states.isNotEmpty()
            val totalsOk = claimOnly || requested.isNotEmpty() || expected == null || listedComplete
            relevant && covered && consistent && metricsOk && totalsOk &&
                (!claimOnly || seen.any { (key,status) -> mayClaim(key) && status == State.CLAIMED }) &&
                seen.none { (key,state) -> state == State.UNSETTLED ||
                    mayPerform(key) && state == State.PENDING ||
                    mayClaim(key) && state != State.CLAIMED && (!claimOnly || state == State.READY) } &&
                attempted.keys.filter { (key,claim) -> included(key) && if (claim) mayClaim(key) else mayPerform(key) }
                    .all { (key,claim) -> seen[key]?.let {
                        it != State.PENDING && it != State.UNSETTLED && (!claim || it == State.CLAIMED)
                    } == true }
        }
        return Verdict(ok, if (ok) "QQ 等级页核验通过。" + receipt
            else "QQ 等级任务仍需核验。请检查剩余任务、领取状态和到账进度，避免重复操作。" + receipt)
    }
}
