/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.core.graph

import ai.sol.next.core.rsi.JccSkillPack

/**
 * Plans local app actions at t = 0ms only when the user named the target and action explicitly.
 *
 * Covers 120+ mainstream apps across E-Commerce, Local Life, Social, Short/Long Video, Music,
 * Maps/Navigation, Finance/Banking, Real Estate, Automotive, Tools, and System Utilities.
 */
object SolInstantIntentLauncher {

    data class GameRequest(val appQuery:String,val rounds:String,val originalTask:String)
    private val gamePlay=Regex("""^(?:(?:你|请|帮我|给我|麻烦|帮忙|现在|直接|先|去|我让你|我让他|我让它)\s*+){0,8}(?:玩|打|来)\s*((?:[一二两三四五六七八九十百0-9]+)(?:局|把|轮|次))\s*(?:游戏)?\s*(.+)$""")
    private val gameQuestion=Regex("""^(?:(?:请|请问|帮我|给我)\s*+){0,8}(?:怎么|如何|怎样|教我|介绍|解释|写.*攻略)|(?:攻略|玩法|怎么玩|操作教程)[？?。.!！]*$""")
    fun gameRequest(text:String):GameRequest? {
        val clean=text.trim()
        if(clean.length !in 4..300 || Regex("""不要操作|不要执行|只解释|^(?:别|不要|请勿|不用)""").containsMatchIn(clean))return null
        val match=gamePlay.matchEntire(clean) ?: return null
        val target=match.groupValues[2].split(Regex("""[，,。；;!！?？\n]|然后|接着|并且|并完成|直到|帮我|给我""")).first()
            .trim().trim('「','」','《','》','“','”','"').trim()
        if(target.length !in 2..60 || target in setOf("游戏","小游戏","手机游戏") || gameQuestion.containsMatchIn(target))return null
        return GameRequest(target,match.groupValues[1],clean)
    }
    fun isGameExplanation(text:String):Boolean = gameQuestion.containsMatchIn(text.trim()) && gameRequest(text)==null

    sealed interface InstantPlan {
        val label: String

        data class DirectDeepLinkFinish(
            val app: String,
            val query: String,
            val packageName: String,
            override val label: String,
        ) : InstantPlan

        data class DirectOpenAppFinish(
            val app: String,
            override val label: String,
        ) : InstantPlan

        data class PrelaunchForLlm(
            val app: String,
            val searchDeepLinkQuery: String = "",
            override val label: String,
        ) : InstantPlan
    }

    // Payment-only guard: blocks real payment/transfer/checkout intents for explicit confirmation
    // WITHOUT blocking non-payment actions or "打开支付宝" / "付款码"!
    private val HIGH_RISK_GUARD_REGEX = Regex(
        """(?:(?<!宝)支付(?!宝|设置|管理|保护|方式)|付款(?!码)|转账|提现|充值|打款|发红包|确认下单|立即购买|\b(?:pay|confirm\s+payment|transfer|withdraw)\b)""",
        RegexOption.IGNORE_CASE,
    )

    private val ZERO_GUI_BYPASS_GUARD = Regex(
        """(验证码|otp|通讯录|联系人|日程|日历|短信|电话|拨打|接听|挂断|钥匙串|密码|电量|存储|通知栏|回复.{0,10}通知)""",
        RegexOption.IGNORE_CASE,
    )

    private val NON_EXECUTION = Regex(
        """(?:不要|不用|无需|不必|别(?:打开|启动|进入|切换|点击|输入|发送|设|调|搜)|请勿|禁止|避免|暂不|先不|如果|假如|能否|怎么(?:打开|设置|输入)|如何(?:打开|设置|输入)|\b(?:don't|do not|never|without|what if|how to)\b)""",
        RegexOption.IGNORE_CASE,
    )
    private val MULTI_APP_OR_NUMBERED = Regex(
        """[1１]\s*[.)、在]|2\s*[.)、在]|(?:然后|并且|再|顺便|和|与|及)\s*(?:打开|启动|进入|切到)|\band\s+(?:open|launch|start)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val MODIFIERS = """(?:(?:你|请|帮我|给我|麻烦|直接|先|立刻|马上|please\b)\s*+){0,8}"""
    private val APP_PREFIX = Regex("""^$MODIFIERS(打开|启动|进入|切到|切换到|开一下|用|在|去|\b(?:open|launch|start)\b)?\s*""", RegexOption.IGNORE_CASE)
    private val OPEN_VERBS = setOf("打开", "启动", "进入", "切到", "切换到", "开一下", "open", "launch", "start")
    private val SEARCH = Regex(
        """^(?:里|中|上|内)?\s*$MODIFIERS(?:继续|重新|再)?(?:搜索一下|搜一下|搜一搜|搜索|搜|查找|找一下|\bsearch(?:\s+for)?\b)\s*(.+)$""",
        RegexOption.IGNORE_CASE,
    )
    private val MUSIC_LISTEN = Regex(
        """^(?:里|中|上|内)?\s*$MODIFIERS(?:听一下|听一听|听|播放|\bplay\b)\s*(.+)$""",
        RegexOption.IGNORE_CASE,
    )
    private val FOREGROUND_CONTINUE_SEARCH = Regex(
        """^$MODIFIERS(?:继续|重新|再)(?:搜索一下|搜一下|搜一搜|搜索|搜|查找|找一下)\s*(.+)$""",
        RegexOption.IGNORE_CASE,
    )
    private val FOREGROUND_BARE_SEARCH = Regex(
        """^$MODIFIERS(?:搜索一下|搜一下|搜一搜|搜索|搜|查找|找一下|\bsearch(?:\s+for)?\b)\s*(.+)$""",
        RegexOption.IGNORE_CASE,
    )
    private val FOLLOWUP = Regex(
        """[，,。；;!?！？\n]|(?:并且|并|然后|接着|之后|随后|以及|顺便|再(?:点|看|查|打开|选择)?|按(?:销量|价格)|排序|筛选|对比|比较|比价|第[一二三四五\d]个|下单|加购|收藏|点赞|关注|评论|截图|告诉我|汇报|整理|总结|汇总|统计|多少钱|多少|价格|评价|详情|哪家|哪个|哪些|便宜|推荐|好不好|有没有|订单|账单|消费|物流|快递)""",
    )
    // Short common nouns/verbs that require an explicit leading verb ("打开设置", "在芒果里") or locative ("设置里")
    // so "设置早上8点闹钟", "文件传输助手", "得到结果后汇总", "芒果多少钱" NEVER false-trigger as target apps!
    private val AMBIGUOUS_BARE_ALIASES = setOf(
        "设置", "文件", "相册", "图库", "日历", "时钟", "闹钟", "相机", "浏览器",
        "得到", "毒", "芒果", "西瓜", "头条", "点评", "叮咚", "朴朴", "山姆", "蛋仔", "王者",
    )
    private val MUSIC_CANONICAL_APPS = setOf(
        "网易云音乐", "QQ音乐", "酷狗音乐", "酷我音乐", "咪咕音乐", "汽水音乐", "喜马拉雅", "Spotify",
    )
    private val EXPLICIT_APP_ACTION = Regex(
        """^(?:[，,]|里|中|上|内|并且|并|然后|接着|帮我|给我|请|直接|把|先|\s)*(?:在|给|发|查|看|搜|找|输入|点击|选择|切换|设置|播放|打开|玩|打|开打|来一局|来一把|排位|匹配|上分|通关|吃鸡|下棋|领|领取|赚|签|签到|做|刷|逛|清)""",
    )
    private val SCREEN_LABEL = Regex("""["“]([^"”\n]+)["”]""")
    private val SEARCH_RESULT = Regex("""搜索结果|没有找到相关|未找到相关|综合排序|按销量|按价格|Search results|No results""", RegexOption.IGNORE_CASE)
    private val SEARCH_RESULT_TAB_CUES = listOf("综合", "销量", "价格", "筛选", "商品", "店铺", "全部", "视频", "用户")
    private val TRAILING = charArrayOf('。', '！', '!', '？', '?')
    private val QUOTES = charArrayOf('「', '」', '“', '”', '"', '\'')

    fun permitsLocalExecution(userIntent: String): Boolean =
        !NON_EXECUTION.containsMatchIn(userIntent)

    fun hasSearchReadback(snapshotText: String, query: String): Boolean {
        if (snapshotText.isBlank() || query.isBlank()) return false
        val cleanQ = query.trim().trim(*QUOTES)
        if (cleanQ.isBlank()) return false
        val hasStrongCue = SEARCH_RESULT.containsMatchIn(snapshotText)
        val hasMultiTabCues = SEARCH_RESULT_TAB_CUES.count { snapshotText.contains(it, ignoreCase = true) } >= 2
        if (!hasStrongCue && !hasMultiTabCues) return false
        val queryTokens = cleanQ.split(Regex("""\s+""")).map { it.trim() }.filter { it.isNotEmpty() }
        val exactLabelMatch = SCREEN_LABEL.findAll(snapshotText).any {
            val label = it.groupValues[1].trim()
            label.equals(cleanQ, ignoreCase = true) ||
                (queryTokens.isNotEmpty() && queryTokens.all { tok -> label.contains(tok, ignoreCase = true) })
        }
        if (exactLabelMatch) return true
        return snapshotText.contains(cleanQ, ignoreCase = true) ||
            (queryTokens.size >= 2 && queryTokens.all { tok -> snapshotText.contains(tok, ignoreCase = true) })
    }

    /** 120+ mainstream Chinese & global apps with exact package names & Deep-Link search capability. */
    internal data class AppEntry(
        val canonical: String,
        val pkg: String,
        val aliases: List<String>,
        val supportsSearchDeepLink: Boolean,
    )

    private val APPS: List<AppEntry> = listOf(
        // Social & Communication
        AppEntry("微信", "com.tencent.mm", listOf("微信", "wechat"), false),
        AppEntry("QQ", "com.tencent.mobileqq", listOf("手机qq", "qq"), false),
        AppEntry("钉钉", "com.alibaba.android.rimet", listOf("钉钉", "dingtalk"), false),
        AppEntry("飞书", "com.ss.android.lark", listOf("飞书", "lark"), false),
        AppEntry("企业微信", "com.tencent.wework", listOf("企业微信", "wework"), false),
        AppEntry("微博", "com.sina.weibo", listOf("微博", "新浪微博", "weibo"), true),
        AppEntry("百度贴吧", "com.baidu.tieba", listOf("百度贴吧", "贴吧", "tieba"), true),
        AppEntry("豆瓣", "com.douban.frodo", listOf("豆瓣", "douban"), true),
        AppEntry("脉脉", "com.taou.maimai", listOf("脉脉", "maimai"), true),
        AppEntry("探探", "com.p1.mobile.putong", listOf("探探"), false),
        AppEntry("Soul", "cn.soulapp.android", listOf("soul"), false),
        AppEntry("知乎", "com.zhihu.android", listOf("知乎", "zhihu"), true),
        AppEntry("小红书", "com.xingin.xhs", listOf("小红书", "xhs"), true),

        // E-Commerce & Retail
        AppEntry("淘宝", "com.taobao.taobao", listOf("淘宝", "手机淘宝", "taobao", "tb"), true),
        AppEntry("天猫", "com.tmall.wireless", listOf("天猫", "手机天猫", "tmall"), true),
        AppEntry("京东", "com.jingdong.app.mall", listOf("京东", "jd"), true),
        AppEntry("京东到家", "com.jingdong.pdj", listOf("京东到家"), true),
        AppEntry("拼多多", "com.xunmeng.pinduoduo", listOf("拼多多", "pdd"), true),
        AppEntry("唯品会", "com.achievo.vipshop", listOf("唯品会", "vipshop"), true),
        AppEntry("闲鱼", "com.taobao.idlefish", listOf("闲鱼", "idlefish"), true),
        AppEntry("转转", "com.wuba.zhuanzhuan", listOf("转转", "zhuanzhuan"), true),
        AppEntry("得物", "com.shizhuang.duapp", listOf("得物", "毒", "dewu"), true),
        AppEntry("1688", "com.alibaba.wireless", listOf("1688", "阿里巴巴"), true),
        AppEntry("淘特", "com.taobao.litetao", listOf("淘特", "淘宝特价版"), true),
        AppEntry("苏宁易购", "com.suning.mobile.ebuy", listOf("苏宁易购", "苏宁", "suning"), true),

        // Local Life, Food & Grocery
        AppEntry("美团外卖", "com.sankuai.meituan.takeoutnew", listOf("美团外卖"), true),
        AppEntry("美团", "com.sankuai.meituan", listOf("美团", "meituan"), true),
        AppEntry("饿了么", "me.ele", listOf("饿了么", "eleme"), true),
        AppEntry("大众点评", "com.dianping.v1", listOf("大众点评", "点评", "dianping"), true),
        AppEntry("盒马", "com.wudaokou.hippo", listOf("盒马", "盒马鲜生"), true),
        AppEntry("叮咚买菜", "com.yaya.zone", listOf("叮咚买菜", "叮咚"), true),
        AppEntry("朴朴超市", "com.pupu.buyer", listOf("朴朴超市", "朴朴"), true),
        AppEntry("山姆会员商店", "cn.walmart.service.app", listOf("山姆会员商店", "山姆", "samsclub"), true),
        AppEntry("肯德基", "com.yek.android.kfc.activitys", listOf("肯德基", "kfc"), false),
        AppEntry("麦当劳", "cn.mcdonalds.mcdonalds", listOf("麦当劳", "金拱门"), false),
        AppEntry("瑞幸咖啡", "com.lucky.luckyclient", listOf("瑞幸咖啡", "瑞幸", "luckin"), false),
        AppEntry("星巴克", "com.starbucks.cn", listOf("星巴克", "starbucks"), false),

        // Video, Short Video & Livestream
        AppEntry("抖音", "com.ss.android.ugc.aweme", listOf("抖音", "douyin"), true),
        AppEntry("抖音极速版", "com.ss.android.ugc.aweme.lite", listOf("抖音极速版"), true),
        AppEntry("快手", "com.smile.gifmaker", listOf("快手", "kuaishou", "kwai"), true),
        AppEntry("快手极速版", "com.kuaishou.nebula", listOf("快手极速版"), true),
        AppEntry("哔哩哔哩", "tv.danmaku.bili", listOf("哔哩哔哩", "b站", "bilibili", "bili"), true),
        AppEntry("爱奇艺", "com.qiyi.video", listOf("爱奇艺", "iqiyi"), true),
        AppEntry("腾讯视频", "com.tencent.qqlive", listOf("腾讯视频", "vqq"), true),
        AppEntry("优酷视频", "com.youku.phone", listOf("优酷视频", "优酷", "youku"), true),
        AppEntry("芒果TV", "com.mgtv.tv", listOf("芒果TV", "芒果tv", "芒果", "mgtv"), true),
        AppEntry("西瓜视频", "com.ss.android.article.video", listOf("西瓜视频", "西瓜"), true),
        AppEntry("斗鱼", "air.tv.douyu.android", listOf("斗鱼", "douyu"), true),
        AppEntry("虎牙直播", "com.duowan.kiwi", listOf("虎牙直播", "虎牙", "huya"), true),
        AppEntry("YouTube", "com.google.android.youtube", listOf("youtube", "油管"), true),

        // Music, Audio & Reading
        AppEntry("网易云音乐", "com.netease.cloudmusic", listOf("网易云音乐", "网易云", "cloudmusic"), true),
        AppEntry("QQ音乐", "com.tencent.qqmusic", listOf("qq音乐", "QQ音乐", "qqmusic"), true),
        AppEntry("酷狗音乐", "com.kugou.android", listOf("酷狗音乐", "酷狗", "kugou"), true),
        AppEntry("酷我音乐", "cn.kuwo.player", listOf("酷我音乐", "酷我", "kuwo"), true),
        AppEntry("咪咕音乐", "cmccwm.mobilemusic", listOf("咪咕音乐", "咪咕"), true),
        AppEntry("喜马拉雅", "com.ximalaya.ting.android", listOf("喜马拉雅", "喜马", "ximalaya"), true),
        AppEntry("微信读书", "com.tencent.weread", listOf("微信读书", "weread"), true),
        AppEntry("番茄免费小说", "com.dragon.read", listOf("番茄免费小说", "番茄小说"), true),
        AppEntry("七猫免费小说", "com.kmxs.reader", listOf("七猫免费小说", "七猫小说", "七猫"), true),
        AppEntry("蜻蜓FM", "fm.qingting.qtradio", listOf("蜻蜓FM", "蜻蜓fm", "蜻蜓"), false),
        AppEntry("得到", "com.luojilab.player", listOf("得到"), false),

        // Maps, Navigation, Travel & Rides
        AppEntry("高德地图", "com.autonavi.minimap", listOf("高德地图", "高德", "amap"), true),
        AppEntry("百度地图", "com.baidu.BaiduMap", listOf("百度地图", "baidumap"), true),
        AppEntry("腾讯地图", "com.tencent.map", listOf("腾讯地图", "qqmap"), true),
        AppEntry("滴滴出行", "com.sdu.didi.psnger", listOf("滴滴出行", "滴滴", "didi"), false),
        AppEntry("花小猪打车", "com.huaxiaozhu.rider", listOf("花小猪打车", "花小猪"), false),
        AppEntry("哈啰", "com.hellobike.city", listOf("哈啰", "哈罗单车", "哈啰单车", "哈啰出行"), false),
        AppEntry("T3出行", "com.t3.passenger", listOf("T3出行", "t3出行", "t3"), false),
        AppEntry("携程旅行", "ctrip.android.view", listOf("携程旅行", "携程", "ctrip"), true),
        AppEntry("去哪儿旅行", "com.Qunar", listOf("去哪儿旅行", "去哪儿", "qunar"), true),
        AppEntry("同程旅行", "com.tongcheng.android", listOf("同程旅行", "同程"), true),
        AppEntry("飞猪旅行", "com.taobao.trip", listOf("飞猪旅行", "飞猪", "fliggy"), true),
        AppEntry("铁路12306", "com.MobileTicket", listOf("铁路12306", "12306"), false),

        // Finance, Payments & Banking
        AppEntry("支付宝", "com.eg.android.AlipayGphone", listOf("支付宝", "alipay"), false),
        AppEntry("云闪付", "com.unionpay", listOf("云闪付", "银联"), false),
        AppEntry("招商银行", "com.cmbchina.ccd.pluto.cmbActivity", listOf("招商银行", "招行"), false),
        AppEntry("中国工商银行", "com.icbc", listOf("中国工商银行", "工商银行", "工行"), false),
        AppEntry("中国建设银行", "com.chinamworld.main", listOf("中国建设银行", "建设银行", "建行"), false),
        AppEntry("中国农业银行", "com.android.bankabc", listOf("中国农业银行", "农业银行", "农行"), false),
        AppEntry("中国银行", "com.boc.bocsoft.mobile.bocmobile", listOf("中国银行", "中行"), false),
        AppEntry("交通银行", "com.bankcomm.Bankcomm", listOf("交通银行", "交行"), false),
        AppEntry("平安口袋银行", "com.pingan.paces.ccms", listOf("平安口袋银行", "平安银行"), false),
        AppEntry("京东金融", "com.jd.jrapp", listOf("京东金融"), false),

        // Real Estate & Automotive
        AppEntry("汽车之家", "com.cubic.autohome", listOf("汽车之家", "autohome"), true),
        AppEntry("懂车帝", "com.ss.android.auto", listOf("懂车帝"), true),
        AppEntry("易车", "com.bitauto.news", listOf("易车", "yiche"), true),
        AppEntry("贝壳找房", "com.lianjia.beike", listOf("贝壳找房", "贝壳"), true),
        AppEntry("链家", "com.homelink.android", listOf("链家"), true),
        AppEntry("安居客", "com.anjuke.android.app", listOf("安居客"), true),

        // News, Content & Search
        AppEntry("今日头条", "com.ss.android.article.news", listOf("今日头条", "头条", "toutiao"), true),
        AppEntry("百度", "com.baidu.searchbox", listOf("百度", "手机百度", "baidu"), true),
        AppEntry("夸克", "com.quark.browser", listOf("夸克", "夸克浏览器", "quark"), true),
        AppEntry("UC浏览器", "com.UCMobile", listOf("UC浏览器", "uc浏览器", "uc"), true),
        AppEntry("腾讯新闻", "com.tencent.news", listOf("腾讯新闻"), false),
        AppEntry("网易新闻", "com.netease.newsreader.activity", listOf("网易新闻"), false),

        // Productivity, Logistics, Recruitment & Tools
        AppEntry("WPS Office", "cn.wps.moffice_eng", listOf("WPS Office", "wps", "WPS"), false),
        AppEntry("扫描全能王", "com.intsig.camscanner", listOf("扫描全能王"), false),
        AppEntry("百度网盘", "com.baidu.netdisk", listOf("百度网盘"), false),
        AppEntry("阿里云盘", "com.alicloud.databox", listOf("阿里云盘"), false),
        AppEntry("网易有道词典", "com.youdao.dict", listOf("网易有道词典", "有道词典", "youdao"), true),
        AppEntry("网易邮箱大师", "com.netease.mail", listOf("网易邮箱大师", "邮箱大师"), false),
        AppEntry("QQ邮箱", "com.tencent.androidqqmail", listOf("QQ邮箱", "qq邮箱"), false),
        AppEntry("腾讯会议", "com.tencent.wemeet.app", listOf("腾讯会议", "wemeet"), false),
        AppEntry("BOSS直聘", "com.hpbr.bosszhipin", listOf("BOSS直聘", "boss直聘"), true),
        AppEntry("菜鸟", "com.cainiao.wireless", listOf("菜鸟", "菜鸟裹裹"), false),
        AppEntry("顺丰速运", "com.sf.activity", listOf("顺丰速运"), false),
        AppEntry("汽水音乐", "com.luna.music", listOf("汽水音乐"), true),
        AppEntry("马蜂窝", "com.mfw.roadbook", listOf("马蜂窝"), true),
        AppEntry("华住会", "com.htinns", listOf("华住会"), false),
        AppEntry("大麦", "cn.damai", listOf("大麦", "大麦网"), true),
        AppEntry("猫眼", "com.sankuai.movie", listOf("猫眼", "猫眼电影"), true),
        AppEntry("淘票票", "com.taobao.movie.android", listOf("淘票票"), true),
        AppEntry("起点读书", "com.qidian.QDReader", listOf("起点读书", "起点"), true),
        AppEntry("TapTap", "com.taptap", listOf("taptap", "TapTap"), true),
        AppEntry("酷安", "com.coolapk.market", listOf("酷安", "coolapk"), true),
        AppEntry("TikTok", "com.zhiliaoapp.musically", listOf("tiktok", "TikTok"), true),
        AppEntry("红果免费短剧", "com.phoenix.read", listOf("红果免费短剧", "红果短剧", "红果"), true),
        AppEntry("返利", "com.fanli.android.fans", listOf("返利", "返利网"), true),
        AppEntry("同花顺", "com.hexin.plat.android", listOf("同花顺"), true),
        AppEntry("交管12123", "com.tmri.app.main", listOf("交管12123", "12123"), false),
        AppEntry("中国电信", "com.ct.client", listOf("中国电信", "电信营业厅"), false),
        AppEntry("翼支付", "com.chinatelecom.bestpayclient", listOf("翼支付"), false),
        AppEntry("米家", "com.xiaomi.smarthome", listOf("米家", "小米米家"), false),
        AppEntry("小米汽车", "com.mi.car.mobile", listOf("小米汽车"), false),
        AppEntry("极氪", "com.zeekrlife.mobile", listOf("极氪", "zeekr"), false),
        AppEntry("Mercedes me", "com.daimler.ris.mercedesme.cn.android", listOf("Mercedes me", "mercedes me", "奔驰app"), false),
        AppEntry("DeepSeek", "com.deepseek.chat", listOf("DeepSeek", "deepseek"), false),
        AppEntry("Kimi", "com.moonshot.kimichat", listOf("Kimi", "kimi"), false),
        AppEntry("豆包", "com.larus.nova", listOf("豆包", "doubao"), false),
        AppEntry("ChatGPT", "com.openai.chatgpt", listOf("ChatGPT", "chatgpt"), false),
        AppEntry("Grok", "ai.x.grok", listOf("Grok", "grok"), false),
        AppEntry("Gemini", "com.google.android.apps.bard", listOf("Gemini", "gemini"), false),
        AppEntry("Outlook", "com.microsoft.office.outlook", listOf("Outlook", "outlook"), false),
        AppEntry("墨迹天气", "com.moji.mjweather", listOf("墨迹天气", "墨迹"), false),
        AppEntry("最美天气", "com.icoolme.android.weather", listOf("最美天气"), false),
        AppEntry("ToDesk", "youqu.android.todesk", listOf("ToDesk", "todesk"), false),
        AppEntry("三星笔记", "com.samsung.android.app.notes", listOf("三星笔记", "备忘录"), false),
        AppEntry("三星健康", "com.sec.android.app.shealth", listOf("三星健康", "Samsung Health"), false),

        // Global Mainstream Apps
        AppEntry("Google Maps", "com.google.android.apps.maps", listOf("Google Maps", "google maps", "谷歌地图", "gmaps"), true),
        AppEntry("Spotify", "com.spotify.music", listOf("Spotify", "spotify", "声破天"), true),
        AppEntry("Telegram", "org.telegram.messenger", listOf("Telegram", "telegram", "电报"), false),
        AppEntry("WhatsApp", "com.whatsapp", listOf("WhatsApp", "whatsapp"), false),
        AppEntry("Twitter", "com.twitter.android", listOf("Twitter", "twitter", "推特"), true),
        AppEntry("Instagram", "com.instagram.android", listOf("Instagram", "instagram"), false),
        AppEntry("Reddit", "com.reddit.frontpage", listOf("Reddit", "reddit"), true),
        AppEntry("GitHub", "com.github.android", listOf("GitHub", "github"), true),
        AppEntry("Netflix", "com.netflix.mediaclient", listOf("Netflix", "netflix", "奈飞", "网飞"), true),
        AppEntry("Amazon", "com.amazon.mShop.android.shopping", listOf("Amazon", "amazon", "亚马逊"), true),
        AppEntry("Gmail", "com.google.android.gm", listOf("Gmail", "gmail", "谷歌邮箱"), false),
        AppEntry("Google Play", "com.android.vending", listOf("Google Play", "google play", "Play Store", "play商店", "谷歌商店"), true),
        AppEntry("Uber", "com.ubercab", listOf("Uber", "uber", "优步"), false),
        AppEntry("DoorDash", "com.dd.doordash", listOf("DoorDash", "doordash"), true),
        AppEntry("Airbnb", "com.airbnb.android", listOf("Airbnb", "airbnb", "爱彼迎"), true),
        AppEntry("Booking.com", "com.booking", listOf("Booking.com", "Booking", "booking"), true),
        AppEntry("Discord", "com.discord", listOf("Discord", "discord"), false),
        AppEntry("Slack", "com.Slack", listOf("Slack", "slack"), false),
        AppEntry("Notion", "notion.id", listOf("Notion", "notion"), false),
        AppEntry("LinkedIn", "com.linkedin.android", listOf("LinkedIn", "linkedin", "领英"), true),
        AppEntry("eBay", "com.ebay.mobile", listOf("eBay", "ebay"), true),
        AppEntry("Walmart", "com.walmart.android", listOf("Walmart", "walmart"), true),
        AppEntry("PayPal", "com.paypal.android.p2pmobile", listOf("PayPal", "paypal"), false),
        AppEntry("Revolut", "com.revolut.revolut", listOf("Revolut", "revolut"), false),
        AppEntry("LINE", "jp.naver.line.android", listOf("LINE", "line", "ライン"), false),
        AppEntry("Mercari", "com.kouzoh.mercari", listOf("Mercari", "mercari", "メルカリ"), true),
        AppEntry("Rakuten", "jp.co.rakuten.android", listOf("Rakuten", "rakuten", "楽天市場", "乐天"), true),
        AppEntry("KakaoTalk", "com.kakao.talk", listOf("KakaoTalk", "kakaotalk", "카카오톡"), false),
        AppEntry("Naver", "com.nhn.android.search", listOf("Naver", "naver", "네이버"), true),
        AppEntry("Coupang", "com.coupang.mobile", listOf("Coupang", "coupang", "쿠팡"), true),
        AppEntry("Grab", "com.grabtaxi.passenger", listOf("Grab", "grab"), false),
        AppEntry("Shopee", "com.shopee.sg", listOf("Shopee", "shopee", "虾皮"), true),
        AppEntry("Lazada", "com.lazada.android", listOf("Lazada", "lazada"), true),
        AppEntry("Mercado Libre", "com.mercadolibre", listOf("Mercado Libre", "mercadolibre"), true),
        AppEntry("Flipkart", "com.flipkart.android", listOf("Flipkart", "flipkart"), true),
        AppEntry("Zomato", "com.application.zomato", listOf("Zomato", "zomato"), true),

        // System Core Apps
        AppEntry("系统设置", "com.android.settings", listOf("系统设置", "手机设置", "设置", "settings"), false),
        AppEntry("相机", "com.android.camera", listOf("相机", "照相机", "camera"), false),
        AppEntry("计算器", "com.android.calculator2", listOf("计算器", "calculator"), false),
        AppEntry("时钟", "com.android.deskclock", listOf("时钟", "闹钟", "clock"), false),
        AppEntry("通讯录", "com.google.android.contacts", listOf("通讯录", "联系人"), false),
        AppEntry("日历", "com.google.android.calendar", listOf("日历", "calendar"), false),
        AppEntry("相册", "com.google.android.apps.photos", listOf("相册", "图库", "photos", "gallery"), false),
        AppEntry("文件管理", "com.android.documentsui", listOf("文件管理", "文件", "files"), false),
        AppEntry("Chrome", "com.android.chrome", listOf("chrome", "Chrome", "谷歌浏览器", "浏览器"), true),

        // Top Mobile Games (Strategy, MOBA, FPS, ARPG, Runner, Racing, Card, Party)
        AppEntry("金铲铲之战", "com.tencent.jkchess", listOf("金铲铲之战", "金铲铲", "铲铲", "云顶之弈手游", "tft"), false),
        AppEntry("王者荣耀", "com.tencent.tmgp.sgame", listOf("王者荣耀", "王者", "hok"), false),
        AppEntry("和平精英", "com.tencent.tmgp.pubgmhd", listOf("和平精英", "pubg"), false),
        AppEntry("英雄联盟手游", "com.tencent.lolm", listOf("英雄联盟手游", "lol手游", "lolm"), false),
        AppEntry("原神", "com.miHoYo.Yuanshen", listOf("原神", "genshin"), false),
        AppEntry("崩坏：星穹铁道", "com.miHoYo.hkrpg", listOf("崩坏：星穹铁道", "崩坏星穹铁道", "星穹铁道", "崩铁", "hsr"), false),
        AppEntry("地铁跑酷", "com.kiloo.subwaysurf", listOf("地铁跑酷", "subwaysurf"), false),
        AppEntry("QQ飞车", "com.tencent.tmgp.speedmobile", listOf("QQ飞车", "qq飞车"), false),
        AppEntry("欢乐斗地主", "com.qqgame.hlddz", listOf("欢乐斗地主", "斗地主"), false),
        AppEntry("JJ斗地主", "cn.jj", listOf("JJ斗地主", "jj斗地主"), false),
        AppEntry("蛋仔派对", "com.netease.party", listOf("蛋仔派对", "蛋仔"), false),
        AppEntry("问道手游", "com.gbits.atm", listOf("问道手游", "问道"), false),
    )

    internal fun exactApp(target: String): AppEntry? {
        val clean = target.trim().trim(*QUOTES)
        return APPS.firstOrNull { entry ->
            clean.equals(entry.pkg, ignoreCase = true) || clean.equals(entry.canonical, ignoreCase = true) ||
                entry.aliases.any { clean.equals(it, ignoreCase = true) }
        }
    }

    /** Public package-name resolver across all 140+ domestic & global app aliases. */
    fun resolvePackageName(target: String): String? = exactApp(target)?.pkg

    private fun isSafePrefixAliasMatch(text: String, alias: String, hasExplicitVerb: Boolean): Boolean {
        if (!text.startsWith(alias, ignoreCase = true)) return false
        val nextCh = text.getOrNull(alias.length)
        if (alias.last().code <= 127 && nextCh != null && nextCh.code <= 127 && nextCh.isLetterOrDigit()) {
            return false
        }
        // Never confuse WeChat's "文件传输助手" with Android Files ("文件")!
        if (alias == "文件" && text.startsWith("文件传输助手")) return false
        if (!hasExplicitVerb && alias.lowercase() in AMBIGUOUS_BARE_ALIASES) {
            val rem = text.substring(alias.length).trimStart()
            return rem.isEmpty() || rem.startsWith("里") || rem.startsWith("中") || rem.startsWith("上") || rem.startsWith("内")
        }
        return true
    }

    private val WECHAT_SEND_SHORTCUT = Regex(
        """^$MODIFIERS(?:给|向)[^，。]{1,24}发(?:个|条)?微信(?:消息)?""",
    )

    internal fun leadingApp(clause: String, requireVerb: Boolean): AppEntry? {
        val clean = clause.trim()
        gameRequest(clean)?.let {return exactApp(it.appQuery)}
        if (WECHAT_SEND_SHORTCUT.containsMatchIn(clean)) {
            return exactApp("微信")
        }
        val prefix = APP_PREFIX.find(clean) ?: return null
        val hasVerb = prefix.groupValues[1].isNotEmpty()
        val remainder = clean.substring(prefix.value.length).trimStart(*QUOTES)
        val recipient = remainder.startsWith("给")
        if (requireVerb && !hasVerb && !recipient) return null
        val text = if (recipient) remainder.removePrefix("给").trimStart() else remainder
        exactApp(text)?.let { exact ->
            if (hasVerb || exact.aliases.none { text.equals(it, ignoreCase = true) && it.lowercase() in AMBIGUOUS_BARE_ALIASES }) {
                return exact
            }
        }
        return APPS.asSequence()
            .flatMap { app -> app.aliases.asSequence().map { app to it } }
            .filter { (_, alias) -> isSafePrefixAliasMatch(text, alias, hasExplicitVerb = hasVerb) }
            .maxByOrNull { (_, alias) -> alias.length }?.first
    }

    /** A routing hint is never permission to execute a prefix of a compound request. */
    fun directAction(userIntent: String, currentForegroundPkg: String = ""): InstantPlan? =
        plan(userIntent, currentForegroundPkg)?.takeUnless { it is InstantPlan.PrelaunchForLlm }

    // A user-specified first action may be executed independently. Never submit a guessed search,
    // open a second app, or treat the app launch as evidence that the rest of the task succeeded.
    private val explicitOpen = Regex("""^$MODIFIERS(?:打开|启动|进入|切到|切换到|开一下|(?:open|start|launch)\s+)\s*""",RegexOption.IGNORE_CASE)
    private val nextInstruction = Regex("""^(?:[,，。:：]\s*)?(?:然后|接着|再|并且|帮我|查看|搜索|查找|查询|搜一下|玩|打一|去查|查一下|找一下|进入|核对|看看|and\s+|then\s+)""",RegexOption.IGNORE_CASE)
    fun explicitFirstOpen(userIntent: String, foreground: String): String? {
        val text = userIntent.trim()
        if (text.length !in 4..180 || !permitsLocalExecution(text) || HIGH_RISK_GUARD_REGEX.containsMatchIn(text) ||
            ZERO_GUI_BYPASS_GUARD.containsMatchIn(text) || MULTI_APP_OR_NUMBERED.containsMatchIn(text) ||
            text.contains('?') || text.contains('？') || isGameExplanation(text)) return null
        val game = gameRequest(text)
        val app = if (game != null) exactApp(game.appQuery) else {
            val prefix = explicitOpen.find(text) ?: return null
            val tail = text.drop(prefix.value.length)
            val match = APPS.asSequence().flatMap { entry -> entry.aliases.asSequence().map { entry to it } }
                .filter { tail.startsWith(it.second,true) }.maxByOrNull { it.second.length } ?: return null
            if (!nextInstruction.containsMatchIn(tail.drop(match.second.length).trimStart())) return null
            match.first
        } ?: return null
        return app.canonical.takeUnless { app.pkg.equals(foreground,true) }
    }

    fun plan(userIntent: String, currentForegroundPkg: String = ""): InstantPlan? {
        val raw = userIntent.trim().trimEnd(*TRAILING)
        if (raw.length !in 3..180 || !permitsLocalExecution(raw)) return null
        if (HIGH_RISK_GUARD_REGEX.containsMatchIn(raw)) return null
        if (currentForegroundPkg.isNotEmpty() && JccSkillPack.isJccContext(raw, currentForegroundPkg)) return null
        if (MULTI_APP_OR_NUMBERED.containsMatchIn(raw) || ZERO_GUI_BYPASS_GUARD.containsMatchIn(raw)) return null

        // A game requested inside WeChat stays in that host. Opening it never completes the match.
        ai.sol.next.core.agent.HostedGameEntry.parse(raw)?.let { game ->
            return if(currentForegroundPkg.equals(game.packageName,true)) null
                else InstantPlan.PrelaunchForLlm(game.host,"","打开「${game.host}」继续小游戏任务")
        }
        gameRequest(raw)?.let { game ->
            val known=exactApp(game.appQuery)
            if(known!=null && currentForegroundPkg.equals(known.pkg,true))return null
            // openApp resolves this explicit label against installed applications. No package is guessed.
            val app=known?.canonical ?: game.appQuery
            return InstantPlan.PrelaunchForLlm(app,"","打开「$app」继续${game.rounds}游戏任务")
        }

        if (WECHAT_SEND_SHORTCUT.containsMatchIn(raw) && !currentForegroundPkg.equals("com.tencent.mm", ignoreCase = true)) {
            return InstantPlan.PrelaunchForLlm("微信", "", "预先打开「微信」")
        }

        val prefix = APP_PREFIX.find(raw) ?: return null
        val verb = prefix.groupValues[1]
        val hasVerb = verb.isNotEmpty()
        val target = raw.substring(prefix.value.length)
        val match = APPS.asSequence()
            .flatMap { entry -> entry.aliases.asSequence().map { entry to it } }
            .filter { (_, alias) -> isSafePrefixAliasMatch(target, alias, hasExplicitVerb = hasVerb) }
            .maxByOrNull { (_, alias) -> alias.length }
        if (match == null) {
            // In-app follow-up search ("继续搜索 RTX 5080 显卡..." or bare "搜索5090"/"搜5090")
            // when the foreground app already supports search Deep-Links!
            val fgApp = currentForegroundPkg.takeIf { it.isNotBlank() }?.let { pkg ->
                APPS.firstOrNull { it.supportsSearchDeepLink && it.pkg.equals(pkg, ignoreCase = true) }
            } ?: return null
            val contSearch = FOREGROUND_CONTINUE_SEARCH.matchEntire(raw)
            if (contSearch != null) {
                val query = contSearch.groupValues[1].trim().trim(*QUOTES)
                if (query.length in 1..36 && !FOLLOWUP.containsMatchIn(query) && SolDeepLinkCatalog.resolve(fgApp.canonical, query) != null) {
                    return InstantPlan.DirectDeepLinkFinish(fgApp.canonical, query, fgApp.pkg, "直达「${fgApp.canonical}」搜索")
                }
                if (FOLLOWUP.containsMatchIn(query)) {
                    val cleanKw = query.substring(0, FOLLOWUP.find(query)!!.range.first)
                        .trim().trim(*QUOTES).removeSuffix("并").removeSuffix("并且").removeSuffix("然后").trim()
                    if (cleanKw.length in 1..32 && SolDeepLinkCatalog.resolve(fgApp.canonical, cleanKw) != null) {
                        return InstantPlan.PrelaunchForLlm(fgApp.canonical, cleanKw, "直达「${fgApp.canonical}」搜索并就绪")
                    }
                }
                return null
            }
            val bareSearch = FOREGROUND_BARE_SEARCH.matchEntire(raw) ?: return null
            val rawQuery = bareSearch.groupValues[1].trim().trim(*QUOTES)
            val cleanKw = if (FOLLOWUP.containsMatchIn(rawQuery)) {
                val cut = rawQuery.substring(0, FOLLOWUP.find(rawQuery)!!.range.first)
                    .trim().trim(*QUOTES).removeSuffix("并").removeSuffix("并且").removeSuffix("然后").trim()
                ai.sol.next.core.hyper.SolProtocolFastRouter.cleanExtractedSearchKeyword(cut)
            } else {
                rawQuery
            }
            if (cleanKw.length in 1..36) {
                val deepLinkKw = if (SolDeepLinkCatalog.resolve(fgApp.canonical, cleanKw) != null) cleanKw else ""
                return InstantPlan.PrelaunchForLlm(fgApp.canonical, deepLinkKw, "在「${fgApp.canonical}」搜索「$cleanKw」")
            }
            return null
        }
        val (app, alias) = match
        val tail = target.substring(alias.length).trim()
        val alreadyOpen = currentForegroundPkg.equals(app.pkg, ignoreCase = true)

        if (verb.lowercase() in OPEN_VERBS && tail.lowercase() in setOf("", "app", "应用", "软件", "游戏")) {
            return InstantPlan.DirectOpenAppFinish(app.canonical, "直达「${app.canonical}」")
        }

        if (!alreadyOpen && app.pkg == "com.tencent.jkchess" && JccSkillPack.isFullMatchIntent(raw)) {
            return InstantPlan.PrelaunchForLlm(app.canonical, "", "预先打开「${app.canonical}」")
        }

        val searchMatch = SEARCH.matchEntire(tail)
            ?: if (app.canonical in MUSIC_CANONICAL_APPS) MUSIC_LISTEN.matchEntire(tail) else null
        searchMatch?.let { search ->
            val query = search.groupValues[1].trim().trim(*QUOTES)
            if (app.supportsSearchDeepLink && query.length in 1..36 &&
                !FOLLOWUP.containsMatchIn(query) && SolDeepLinkCatalog.resolve(app.canonical, query) != null
            ) {
                return InstantPlan.DirectDeepLinkFinish(app.canonical, query, app.pkg, "直达「${app.canonical}」搜索")
            }
            if (app.supportsSearchDeepLink && FOLLOWUP.containsMatchIn(query)) {
                val rawKw = query.substring(0, FOLLOWUP.find(query)!!.range.first)
                    .trim().trim(*QUOTES).removeSuffix("并").removeSuffix("并且").removeSuffix("然后").trim()
                val cleanKw = ai.sol.next.core.hyper.SolProtocolFastRouter.cleanExtractedSearchKeyword(rawKw)
                if (cleanKw.length in 1..32 && SolDeepLinkCatalog.resolve(app.canonical, cleanKw) != null) {
                    return InstantPlan.PrelaunchForLlm(app.canonical, cleanKw, "直达「${app.canonical}」搜索并就绪")
                }
            }
            val specKw = if (app.supportsSearchDeepLink) {
                ai.sol.next.core.hyper.SolProtocolFastRouter.extractSpeculativeSearchQuery(raw, app.canonical)
            } else ""
            if (specKw.isNotBlank() && SolDeepLinkCatalog.resolve(app.canonical, specKw) != null) {
                return InstantPlan.PrelaunchForLlm(app.canonical, specKw, "直达「${app.canonical}」搜索「$specKw」并就绪")
            }
            if (!alreadyOpen) {
                return InstantPlan.PrelaunchForLlm(app.canonical, "", "预先打开「${app.canonical}」")
            }
        }
        // Even for compound shopping/bargaining/delivery commands ("去淘宝上找个卖5090的商家，讲价" / "在美团找评分最高的黄焖鸡外卖"),
        // extract the speculative search keyword and teleport STRAIGHT into the target search results at t=0ms!
        if (app.supportsSearchDeepLink) {
            val specKw = ai.sol.next.core.hyper.SolProtocolFastRouter.extractSpeculativeSearchQuery(raw, app.canonical)
            if (specKw.isNotBlank() && SolDeepLinkCatalog.resolve(app.canonical, specKw) != null) {
                return InstantPlan.PrelaunchForLlm(app.canonical, specKw, "0ms 直达「${app.canonical}」搜索「$specKw」")
            }
        }
        if (!alreadyOpen && app.pkg == "com.eg.android.AlipayGphone" &&
            (tail.contains("积分") || tail.contains("会员") || tail.contains("签到"))
        ) {
            return InstantPlan.PrelaunchForLlm(app.canonical, "会员积分", "0ms 直达「支付宝会员·领积分」")
        }
        if (!alreadyOpen && EXPLICIT_APP_ACTION.containsMatchIn(tail)) {
            return InstantPlan.PrelaunchForLlm(app.canonical, "", "预先打开「${app.canonical}」")
        }
        return null
    }
}
