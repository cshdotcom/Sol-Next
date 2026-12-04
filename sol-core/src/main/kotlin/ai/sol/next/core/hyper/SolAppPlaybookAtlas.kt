/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project (v9.5.0 Complete 135+ Mainstream App Full-Lifecycle Atlas)
 */

package ai.sol.next.core.hyper

/**
 * **Sol Next v9.5.0 — Complete 135+ Mainstream App Full-Lifecycle Expert Playbook Atlas**
 *
 * Covers the ENTIRE core feature set (navigation, search/filter, content creation/posting,
 * messaging/interaction, orders/after-sales, settings/account, popup traps & safety gates)
 * of **135+ mainstream Chinese & global apps** across all 14 vertical categories, PLUS
 * **14 Universal Category Archetypes** so any long-tail app also works smoothly on the first try.
 *
 * **Zero-Token Progressive Disclosure**: adds `0` tokens when no app is matched; injects ONLY
 * the exact ~150-token expert guide of the 1–2 matched apps (`~40 KB` total bytecode, `<0.04 MB` APK).
 */
object SolAppPlaybookAtlas {

    enum class Category(val labelZh: String, val universalSop: String) {
        SOCIAL("社交通讯", "顶栏搜索直找人/群/内容；底栏切消息/联系人/动态/我的；发消息、加好友、发动态直接执行，仅涉及转账发红包付款时请用户确认。"),
        VIDEO("影音短视频", "右上角或顶部搜索框直搜；结果页按视频/用户/合集/最新筛选；播放页管点赞/评论/收藏/转发/倍速/清晰度；遇青少年/升级/推广弹窗直接关闭。"),
        ECOMMERCE("电商生鲜二手", "优先 ui_compound_action 直搜；按销量/好评/自营/价格区间筛选并避开广告位；进详情核对 SKU 规格、券后价、发货地与差评；底栏「我的」查订单/物流/售后退款；付款前交由用户确认。"),
        LOCAL_LIFE("外卖本地生活", "先核对顶部收货地址/定位；从首页对应频道进搜索；按好评/销量/距离与满减神券对比实付；查券/卡包/订单走「我的」；付款前由用户确认。"),
        TRAVEL("出行地图票务", "核对出发地/定位与日期时间；搜索准确地点/车次/航班/酒店；对比耗时、路线、余票、退改政策与含税总价；开始导航可直接执行，付款前由用户确认。"),
        WORK("办公网盘笔记", "优先顶部全局搜索直找人、群、文档、邮件、日程或文件；底栏切消息/日历/文档/工作台/云盘；支持新建文档/待办/会议/上传分享；按用户指令直接执行，无需中途反问。"),
        FINANCE("金融支付银行", "优先顶部搜索栏或直达链接进目标页；查余额/账单/行情/领积分/赚积分任务直接自主完成；仅在真正涉及付款、转账或真实花钱交易的最后一步停下由用户确认。"),
        AUDIO_READ("音乐音频阅读", "顶部搜索直搜歌名/歌手/书名/播客；切单曲/歌单/专辑/章节；支持播放/暂停/切歌/收藏/加入书架/调倍速定时；播控优先系统媒体通道零延迟。"),
        AI_BROWSER("AI与浏览器", "纯网页信息读取/查文档/总结优先用无头 browser_agent 极速直取；需在浏览器或 AI App 内操作时走顶栏搜索/新建对话/切换模型/历史记录管理。"),
        GOV_UTIL("政务快递工具", "政务/运营商先用顶部搜索直达办件、查违章、查话费流量或医保；快递 App 首页直看包裹或输单号查物流；修图/剪辑按导入→模板/滤镜/字幕→导出流程直接执行；仅缴费付款前确认。"),
        HEALTH("医疗健康运动", "运动类切运动/课程/记录/数据汇总；医疗挂号/问诊先选城市医院科室医生与号源时间，仅付款前由用户确认。"),
        CAREER_AUTO("招聘房产汽车", "顶部搜岗位/小区/车型，善用城市/薪资/户型/价格筛选；收藏对比多家详情与口碑；仅涉及定金或付款前由用户确认。"),
        EDUCATION("教育学习翻译", "搜课程/单词/题库/译文，支持切换学习计划、查词典例句、收藏错题或播放听力课程。"),
        SYSTEM_GAME("系统与热门游戏", "系统查询与硬件开关优先 sys_action 零 Token 直通；系统设置善用顶部搜索框直达深层开关；游戏场景按需切实时操控或局内策略，绝不触碰充值付费。"),
    }

    data class AppPlaybook(
        val id: String,
        val appName: String,
        val category: Category,
        val packageHints: List<String>,
        val aliases: List<String>,
        val fullGuide: String,
    )

    private fun app(
        id: String,
        name: String,
        cat: Category,
        pkgs: List<String>,
        aliases: List<String>,
        guide: String,
    ) = AppPlaybook(id, name, cat, pkgs, aliases, guide)

    val PLAYBOOKS: List<AppPlaybook> = listOf(
        // =========================================================================
        // 1. 社交与通讯 (13 Apps)
        // =========================================================================
        app("wechat", "微信", Category.SOCIAL, listOf("com.tencent.mm"), listOf("微信", "wechat", "朋友圈", "公众号", "视频号", "小程序", "小游戏"),
            "全功能：若启动后停在公众号文章/网页旧页面（顶部有×或无底栏四Tab），先点左上角「×」或返回回到微信四Tab首页。顶部放大镜直搜人/群/聊天记录/公众号/小程序/文章；底栏「微信」看会话（首页下拉可直达最近小程序）、「通讯录」找人/标签、「发现」进朋友圈/视频号/扫一扫/看一看/小程序/游戏、「我」管支付账单/收藏/设置。进微信小程序/小游戏（如欢乐斗地主）最快路径：底栏「发现」→「小程序」→ 顶部搜索目标名称点击直进（或在首页顶栏搜名称后切「小程序」标签）；进入小游戏后避开右上角微信胶囊，遇授权/协议勾选框先勾选并点允许。发消息、发朋友圈直接执行，仅转账发红包付款前询问确认。"),
        app("qq", "QQ", Category.SOCIAL, listOf("com.tencent.mobileqq"), listOf("qq", "扣扣", "qq空间", "qq频道"),
            "全功能：顶栏直搜好友/群/频道/文件；底栏切消息/频道/联系人/动态（QQ空间）；左上角头像进文件管理、钱包与设置；发消息直接执行，仅涉及付款转账前确认。"),
        app("xiaohongshu", "小红书", Category.SOCIAL, listOf("com.xingin.xhs"), listOf("小红书", "xhs", "红书", "种草", "避坑攻略"),
            "全功能：ui_compound_action 直搜或右上角放大镜搜；结果页「筛选」可切综合/最新/最热与图文/视频；连读高赞正文+置顶热评整理攻略；底栏含首页/热门/「+」发笔记/消息/我（收藏点赞与订单）。"),
        app("weibo", "微博", Category.SOCIAL, listOf("com.sina.weibo"), listOf("微博", "weibo", "微博热搜", "热搜榜"),
            "全功能：「发现」→「微博热搜」看实时热榜；顶栏搜索切「综合/实时/热门/用户/视频」；右上角「+」发微博；「消息」看私信评论、「我」管关注收藏草稿。自动跳过推广广告。"),
        app("douban", "豆瓣", Category.SOCIAL, listOf("com.douban.frodo"), listOf("豆瓣", "豆瓣评分", "影评", "书评"),
            "全功能：顶栏搜电影/图书/小组；进条目看评分、人数、简介与高赞短评/长评；支持标记想看/看过/在读、逛小组讨论及查看书影音榜单。"),
        app("soul", "Soul", Category.SOCIAL, listOf("cn.soulapp.android"), listOf("soul"),
            "全功能：底栏星球匹配/广场动态/发瞬间/聊天/自己；广场顶部搜话题，发帖与私聊发送前需确认。"),
        app("tantan", "探探", Category.SOCIAL, listOf("com.p1.mobile.putong"), listOf("探探"),
            "全功能：首页卡片浏览、底部切发现/消息/我；发消息或开通会员前由用户确认。"),
        app("momo", "陌陌", Category.SOCIAL, listOf("com.immomo.momo"), listOf("陌陌"),
            "全功能：附近动态/直播/消息/个人中心；互动发送与打赏充值前必须由用户确认。"),
        app("whatsapp", "WhatsApp", Category.SOCIAL, listOf("com.whatsapp"), listOf("whatsapp", "瓦次"),
            "全功能：顶栏搜索联系人/群/消息；底栏切 Chats/Updates/Calls；支持查未读、草拟回复（发送前确认）及管理媒体文件。"),
        app("telegram", "Telegram", Category.SOCIAL, listOf("org.telegram.messenger", "org.telegram.messenger.web"), listOf("telegram", "电报", "tg"),
            "全功能：右上角放大镜搜频道/群/Bot/消息；左上菜单进 Saved Messages/联系人/设置；支持查频道摘要与草拟回复（发送前确认）。"),
        app("discord", "Discord", Category.SOCIAL, listOf("com.discord"), listOf("discord", "dc"),
            "全功能：左侧栏切服务器与子频道，底栏切私信/通知/个人设置；顶栏放大镜按频道或发言人精确检索。"),
        app("x_twitter", "X (Twitter)", Category.SOCIAL, listOf("com.twitter.android"), listOf("twitter", "推特", "x平台"),
            "全功能：底栏首页/搜索趋势(Explore)/通知/私信；搜关键词可切 Top/Latest/People；发推与私信发送前确认。"),
        app("instagram", "Instagram", Category.SOCIAL, listOf("com.instagram.android"), listOf("instagram", "ins"),
            "全功能：底栏首页/搜索发现/Reels/消息/主页；支持浏览帖子评论、保存收藏与查私信（发送前确认）。"),

        // =========================================================================
        // 2. 短视频、长视频与直播 (13 Apps)
        // =========================================================================
        app("douyin", "抖音", Category.VIDEO, listOf("com.ss.android.ugc.aweme", "com.ss.android.ugc.aweme.lite"), listOf("抖音", "douyin", "抖音极速版"),
            "全功能：优先 ui_compound_action(app_search, 抖音) 或右上放大镜；结果页切综合/视频/用户/直播/商品，点筛选选「最新发布/最多点赞」；播页右侧竖排头像/点赞/评论/收藏/转发；底栏含首页/朋友/「+」发作品/消息/我（喜欢收藏订单）；撸金币/领金币任务进「来赚钱/赚钱」页，签到/开宝箱/看广告遇倒计时耐心等待后再点×领取；关青少年与升级弹窗；下单打赏前确认。"),
        app("kuaishou", "快手", Category.VIDEO, listOf("com.smile.gifmaker", "com.kuaishou.nebula"), listOf("快手", "快手极速版", "kuaishou"),
            "全功能：右上搜索切视频/用户/直播/商品；顶栏切关注/发现/同城；右侧管点赞评论收藏；左上菜单进订单/钱包/设置；撸金币/领红包任务进「去赚钱/赚钱」页，按顺序做签到/开宝箱/逛街/看广告倒计时任务，非领金币任务则自动关掉红包挂件弹窗。"),
        app("bilibili", "哔哩哔哩", Category.VIDEO, listOf("tv.danmaku.bili"), listOf("哔哩哔哩", "b站", "bilibili", "小破站"),
            "全功能：顶部搜索框直搜，结果页切综合/番剧/UP主/专栏并按最多播放/最新发布/最多弹幕排序；播放页支持简介、选集、评论区热评课代表、一键三连、倍速与清晰度；底栏「我的」查历史记录/稍后再看/收藏夹。"),
        app("tencent_video", "腾讯视频", Category.VIDEO, listOf("com.tencent.qqlive"), listOf("腾讯视频", "腾视"),
            "全功能：顶栏搜剧名/电影/综艺/动漫；进详情页选集、切清晰度、投屏或加入追剧；「个人中心」看观看历史与缓存；跳过开屏广告，续费会员前确认。"),
        app("iqiyi", "爱奇艺", Category.VIDEO, listOf("com.qiyi.video"), listOf("爱奇艺", "奇艺"),
            "全功能：顶栏搜索直达剧集/电影，支持选集、弹幕开关、倍速、预约与下载缓存；「我的」查历史/收藏/会员到期。"),
        app("youku", "优酷", Category.VIDEO, listOf("com.youku.phone"), listOf("优酷", "youku"),
            "全功能：顶栏搜索剧集综艺，支持选集、清晰度、离线缓存与「我的」历史续播；自动关闭会员续费弹窗。"),
        app("mgtv", "芒果TV", Category.VIDEO, listOf("com.hunantv.imgo.activity", "com.hunantv.imgo.samsung"), listOf("芒果tv", "芒果视频"),
            "全功能：顶栏搜综艺与剧集，支持正片/加更/花絮切换、倍速播放与观看历史管理；自动跳过开屏广告与会员续费弹窗。"),
        app("xigua", "西瓜视频", Category.VIDEO, listOf("com.ss.android.article.video"), listOf("西瓜视频"),
            "全功能：顶栏搜中长视频与影视解说，支持选集、倍速、评论区与个人历史收藏管理。"),
        app("huya", "虎牙直播", Category.VIDEO, listOf("com.duowan.kiwi"), listOf("虎牙", "虎牙直播"),
            "全功能：顶部搜主播/游戏分区/赛事，直播间切清晰度与弹幕开关；送礼充值前必须停下确认。"),
        app("douyu", "斗鱼直播", Category.VIDEO, listOf("air.tv.douyu.android"), listOf("斗鱼", "斗鱼直播"),
            "全功能：顶栏搜主播/分区/赛事回放，支持画质与弹幕控制；打赏充值前必须确认。"),
        app("youtube", "YouTube", Category.VIDEO, listOf("com.google.android.youtube"), listOf("youtube", "油管", "ytb"),
            "全功能：顶部放大镜搜视频/频道，点筛选按上传日期/观看次数/时长过滤；支持展开简介字幕、看热评、收藏 Watch Later 与播放速度控制。"),
        app("tiktok", "TikTok", Category.VIDEO, listOf("com.zhiliaoapp.musically", "com.ss.android.ugc.trill"), listOf("tiktok", "国际版抖音"),
            "全功能：右上搜索切 Top/Videos/Users/Sounds；右侧点赞/评论/收藏/转发；个人页管理喜欢与收藏夹。"),
        app("netflix", "Netflix", Category.VIDEO, listOf("com.netflix.mediaclient"), listOf("netflix", "奈飞", "网飞"),
            "全功能：顶栏搜片名/演员，支持 My List 收藏、选季选集、字幕音轨切换与离线下载管理。"),

        // =========================================================================
        // 3. 综合电商、生鲜与二手潮玩 (14 Apps)
        // =========================================================================
        app("taobao", "淘宝", Category.ECOMMERCE, listOf("com.taobao.taobao"), listOf("淘宝", "天猫", "taobao", "tmall"),
            "全功能：ui_compound_action 直搜；结果页按销量/价格/天猫/包邮筛选，识别避开「广告」标；详情页看券后价、参数、SKU 实价、发货地、问大家与中差评；支持加购/收藏/进店领券/比价；「我的淘宝」查待付款/待发货/待收货物流/退款售后与客服；提交订单付款前严守用户确认。"),
        app("jd", "京东", Category.ECOMMERCE, listOf("com.jingdong.app.mall"), listOf("京东", "jd", "京东自营"),
            "全功能：顶栏直搜，买数码家电优先勾「京东自营/京东物流」与百亿补贴/国补；对比价格/销量/好评率/售后质保；「我的」查订单物流、价保申请、售后退换与客服；下单支付前确认。"),
        app("pdd", "拼多多", Category.ECOMMERCE, listOf("com.xunmeng.pinduoduo"), listOf("拼多多", "拼夕夕", "pdd", "百亿补贴"),
            "全功能：先安全关掉现金/红包/砍价弹窗！品牌数码走首页「百亿补贴」认准品牌黑标/官方旗舰店；务必点进 SKU 规格页核对真实版本价（防低价配件引流）；「个人中心」查订单物流、催发货、退货退款与商家客服；付款前严守用户确认。"),
        app("vipshop", "唯品会", Category.ECOMMERCE, listOf("com.achievo.vipshop"), listOf("唯品会"),
            "全功能：顶栏搜品牌或服饰品类，筛选尺码/折扣/自营特卖；「个人中心」管购物车、订单与上门退换；下单支付前确认。"),
        app("suning", "苏宁易购", Category.ECOMMERCE, listOf("com.suning.mobile.ebuy"), listOf("苏宁", "苏宁易购"),
            "全功能：顶栏搜家电数码，勾选自营与以旧换新补贴筛选；个人中心查订单安装与售后。"),
        app("xianyu", "闲鱼", Category.ECOMMERCE, listOf("com.taobao.idlefish"), listOf("闲鱼", "咸鱼", "二手交易"),
            "全功能：搜索后点「筛选」设价格区间、勾「个人闲置」「芝麻信用极好」，按「最新发布」找高性价比好物；必看卖家评价与历史动态避坑；支持收藏、对比多条商品、查我的发布与订单物流；发私聊或拍下付款前确认。"),
        app("zhuanzhuan", "转转", Category.ECOMMERCE, listOf("com.wuba.zhuanzhuan"), listOf("转转"),
            "全功能：搜索二手数码/图书，优先看官方验机报告（成色/电池效率/维修史）与质保条款；下单支付前确认。"),
        app("dewu", "得物", Category.ECOMMERCE, listOf("com.shizhuang.duapp"), listOf("得物", "毒app", "潮鞋"),
            "全功能：底栏「购买」顶栏搜索；选准尺码/配色对比普通发货/闪电直发实时价与历史价格走势；支持鉴别服务与订单查询；付款前确认。"),
        app("hema", "盒马", Category.ECOMMERCE, listOf("com.wudaokou.hippo"), listOf("盒马", "盒马鲜生"),
            "全功能：先核对顶部收货地址与配送时段！顶栏搜生鲜食材对比规格/今日特价/晚间折扣，支持加入购物车与订单配送追踪；结算支付前确认。"),
        app("dingdong", "叮咚买菜", Category.ECOMMERCE, listOf("com.yaya.zone"), listOf("叮咚", "叮咚买菜"),
            "全功能：核对顶部定位地址，搜索蔬菜肉蛋对比重量单价与满减券，加入购物车并核对起送费；付款前确认。"),
        app("samsclub", "山姆会员商店", Category.ECOMMERCE, listOf("cn.samsclub.app"), listOf("山姆", "山姆会员"),
            "全功能：区分「极速达(1小时)」与「全城配/全国配」，搜爆品对比规格单价，加购与查订单；结算支付前确认。"),
        app("pupu", "朴朴超市", Category.ECOMMERCE, listOf("com.pupumall.customer"), listOf("朴朴", "朴朴超市"),
            "全功能：核对定位地址，搜索日用生鲜对比特价与满减券，加购并查配送进度；付款前确认。"),
        app("amazon", "Amazon", Category.ECOMMERCE, listOf("com.amazon.mShop.android.shopping"), listOf("amazon", "亚马逊"),
            "全功能：Search bar 直搜，筛选 Prime / Avg Customer Review / Price；核对 Sold by、运费税费与近期差评；Your Orders 查物流退货；Checkout 前确认。"),
        app("popmart", "泡泡玛特", Category.ECOMMERCE, listOf("com.popmart.app", "com.paquapp.mall"), listOf("泡泡玛特", "popmart", "盲盒"),
            "全功能：顶栏搜 IP 系列（如星星人/MOLLY/DIMOO/LABUBU），查看发售日历、现货/抽盒机规则与订单物流；付款抽盒前严格确认。"),

        // =========================================================================
        // 4. 外卖、餐饮与本地生活 (12 Apps)
        // =========================================================================
        app("meituan", "美团", Category.LOCAL_LIFE, listOf("com.sankuai.meituan"), listOf("美团", "美团团购", "美团神券"),
            "全功能：进入后若弹出神券/红包/定位/会员弹窗先点右上角×或返回跳过；先核对左上角地址，直接点顶栏搜索框或进入外卖/美食团购/酒店/猫眼电影/买药/闪购频道；搜索后按好评/销量/距离排序，H5/团购卡片结合 OCR 坐标精准点击，必看神券满减、起送配送费与真实差评；「我的」查券包、订单与退款；支付下单前确认。"),
        app("meituan_waimai", "美团外卖", Category.LOCAL_LIFE, listOf("com.sankuai.meituan.takeoutnew"), listOf("美团外卖", "点外卖"),
            "全功能：核对地址→搜菜品→按好评/销量/减配送费排序→领神券对比实付预估→选规格加购→查配送进度；提交订单支付前确认。"),
        app("eleme", "饿了么", Category.LOCAL_LIFE, listOf("me.ele"), listOf("饿了么", "饿了吗"),
            "全功能：核对顶部定位地址，关掉红包弹窗；搜菜品按评分/销量/爆红包筛选，进店领满减券并核对打包配送费；「我的」查订单物流与客服；结算支付前确认。"),
        app("dianping", "大众点评", Category.LOCAL_LIFE, listOf("com.dianping.v1"), listOf("大众点评", "点评", "必吃榜", "探店"),
            "全功能：顶栏搜餐厅/商圈/玩乐，切好评榜/必吃榜/热门榜；看人均、团购套餐、营业时间、排队取号与最新评价，整理 Top 3 优选及避坑；买券订座前确认。"),
        app("luckin", "瑞幸咖啡", Category.LOCAL_LIFE, listOf("com.lucky.luckyclient"), listOf("瑞幸", "瑞幸咖啡", "luckin"),
            "全功能：选「自提/外送」并核对最近门店；领 9.9 券后选饮品（温度/糖度/浓缩），加购核对券后实付；下单支付前确认。"),
        app("starbucks", "星巴克", Category.LOCAL_LIFE, listOf("com.starbucks.cn"), listOf("星巴克", "starbucks"),
            "全功能：进「啡快」选最近门店或「专星送」，自定义杯型/温度/奶基/糖浆，查星礼卡与券包；支付前确认。"),
        app("mcdonalds", "麦当劳", Category.LOCAL_LIFE, listOf("com.mcdonalds.gma.cn"), listOf("麦当劳", "金拱门", "麦乐送"),
            "全功能：切到店取餐/麦乐送，先看「领券中心/随心配 1+1」选最省组合；下单支付前确认。"),
        app("kfc", "肯德基", Category.LOCAL_LIFE, listOf("com.yek.android.kfc.activitys"), listOf("肯德基", "kfc", "疯狂星期四"),
            "全功能：核对门店→查看「我的卡包/疯狂星期四/大神卡」优惠→选餐加购；支付前确认。"),
        app("chagee", "霸王茶姬", Category.LOCAL_LIFE, listOf("com.chagee.app"), listOf("霸王茶姬"),
            "全功能：选门店自提/外卖，点选热门伯牙绝弦等饮品（冰度/甜度），查优惠券；付款前确认。"),
        app("mixue", "蜜雪冰城", Category.LOCAL_LIFE, listOf("com.mxbc.mxsa"), listOf("蜜雪冰城", "雪王"),
            "全功能：核对最近门店自提/外卖，选饮品冰甜度与优惠券；支付前确认。"),
        app("maoyan", "猫眼电影", Category.LOCAL_LIFE, listOf("com.sankuai.movie"), listOf("猫眼", "猫眼电影", "买电影票", "看电影"),
            "全功能：选城市→搜热映电影→查评分评论、附近影院场次、黄金排座余位与票价对比；锁座支付前确认。"),
        app("wuba", "58同城", Category.LOCAL_LIFE, listOf("com.wuba"), listOf("58同城", "58"),
            "全功能：按租房/保洁维修/二手车/搬家分区检索并筛选区域与价格，防中介低价引流；留电话或下单前确认。"),

        // =========================================================================
        // 5. 出行、地图、票务与酒旅 (14 Apps)
        // =========================================================================
        app("amap", "高德地图", Category.TRAVEL, listOf("com.autonavi.minimap"), listOf("高德", "高德地图", "高德打车", "导航"),
            "全功能：ui_compound_action 直搜目的地；选准 POI 点「路线」对比驾车/公交地铁/骑行/步行耗时、红绿灯与拥堵；可点「开始导航」；查附近美食/加油/充电桩；打车切「打车」Tab 对比各平台预估价（确认呼叫前请用户确认）。"),
        app("bmap", "百度地图", Category.TRAVEL, listOf("com.baidu.BaiduMap"), listOf("百度地图"),
            "全功能：顶栏搜地点或周边设施，点「路线/到这去」对比多出行方式与实时路况，支持开始导航、查公交实时到站与打车估价。"),
        app("tmap", "腾讯地图", Category.TRAVEL, listOf("com.tencent.map"), listOf("腾讯地图"),
            "全功能：搜索目的地对比驾车/公交/步行路线与实时拥堵，支持开始导航与周边检索。"),
        app("didi", "滴滴出行", Category.TRAVEL, listOf("com.sdu.didi.psnger"), listOf("滴滴", "滴滴出行", "打车", "快车", "专车", "顺风车"),
            "全功能：先核对绿色上车点定位！点「你要去哪儿」输终点，对比特惠/快车/特快/专车预估价与预计等待分钟数；支持预约用车、顺风车与行程订单查询；**点「确认呼叫」前必须交由用户确认**。"),
        app("huaxiaozhu", "花小猪打车", Category.TRAVEL, listOf("com.huaxiaozhu.rider"), listOf("花小猪", "花小猪打车"),
            "全功能：核对定位与终点，对比一口价与优惠券；呼叫确认前请用户点头。"),
        app("caocao", "曹操出行", Category.TRAVEL, listOf("cn.caocaokeji.user"), listOf("曹操出行", "曹操打车"),
            "全功能：核对上车点输终点，对比新能源专车/惠选预估价；确认呼叫前请用户确认。"),
        app("hellobike", "哈啰", Category.TRAVEL, listOf("com.jingyao.easybike"), listOf("哈啰", "哈啰出行", "哈啰单车", "哈啰顺风车"),
            "全功能：支持附近单车/助力车扫码、顺风车预约查价、打车与租车；锁单付款前确认。"),
        app("12306", "铁路12306", Category.TRAVEL, listOf("com.MobileTicket"), listOf("12306", "铁路12306", "火车票", "高铁票", "动车票"),
            "全功能：首页设出发地、目的地、出发日期（按需勾「只看高铁/动车」与学生票），点「查询车票」；汇总有票车次时刻、历时、二等/一等/商务座余票与票价；支持查候补、正晚点、检票口与已购订单改签退票；锁座付款/退票前必须用户确认。"),
        app("ctrip", "携程旅行", Category.TRAVEL, listOf("ctrip.android.view"), listOf("携程", "携程旅行", "订酒店", "订机票"),
            "全功能：首页进酒店/机票/火车票/旅游门票；精准设城市与日期，按评分/位置/低价优先/免费取消筛选，核对含税总价与差评，输出 Top 3 对比方案；订单管理查行程退改；预订支付前确认。"),
        app("qunar", "去哪儿旅行", Category.TRAVEL, listOf("com.Qunar"), listOf("去哪儿", "去哪儿旅行"),
            "全功能：机票低价日历比价、酒店筛选评分位置与取消政策、火车票查询与行程单管理；下单支付前确认。"),
        app("fliggy", "飞猪旅行", Category.TRAVEL, listOf("com.taobao.trip"), listOf("飞猪", "飞猪旅行"),
            "全功能：搜机票/酒店/景点门票，核对会员权益、机建燃油与退改规则，对比性价比方案；支付前确认。"),
        app("umetrip", "航旅纵横", Category.TRAVEL, listOf("com.umetrip.android.msky.app"), listOf("航旅纵横", "查航班", "值机"),
            "全功能：查航班动态/登机口/延误概率/值机选座与行程卡片；值机选座提交前确认座位号。"),
        app("tongcheng", "同程旅行", Category.TRAVEL, listOf("com.tongcheng.android"), listOf("同程", "同程旅行"),
            "全功能：查机票/火车票/汽车票/酒店并对比实付总价与退改规则；下单付款前确认。"),
        app("uber", "Uber", Category.TRAVEL, listOf("com.ubercab"), listOf("uber", "优步"),
            "全功能：输入目的地对比 UberX/Comfort/Black 估价与 ETA；Confirm Ride 前请用户确认。"),

        // =========================================================================
        // 6. 办公协作、云盘与笔记 (15 Apps)
        // =========================================================================
        app("feishu", "飞书", Category.WORK, listOf("com.ss.android.lark"), listOf("飞书", "lark", "飞书文档"),
            "全功能：顶栏全局搜索直达人/群/云文档/日程/邮件；底栏切消息/日历/工作台/云文档；支持读文档总结、查未读、查日程安排、新建日程/纪要及按用户指示直接发送消息。"),
        app("dingtalk", "钉钉", Category.WORK, listOf("com.alibaba.android.rimet"), listOf("钉钉", "dingtalk", "钉钉打卡"),
            "全功能：顶栏搜索联系人/群/审批/文档；底栏消息/文档/工作台（考勤打卡/请假审批/报销）/通讯录；按用户指令直接完成消息、打卡或审批。"),
        app("wecom", "企业微信", Category.WORK, listOf("com.tencent.wework"), listOf("企业微信", "企微"),
            "全功能：顶部放大镜搜同事/客户群/文档/邮件；底栏消息/邮件/文档/工作台/通讯录；按用户指令直接完成查阅、回复或审批。"),
        app("tencent_meeting", "腾讯会议", Category.WORK, listOf("com.tencent.wemeet.app"), listOf("腾讯会议", "开会", "视频会议"),
            "全功能：首页支持「加入会议」（输会议号与昵称，默认先确认麦克风/摄像头开关）、「预定会议」、「历史会议/录制纪要」查看。"),
        app("zoom", "Zoom", Category.WORK, listOf("us.zoom.videomeetings"), listOf("zoom"),
            "全功能：Join Meeting / Schedule / Meetings 列表，入会前先核对静音与关闭摄像头选项。"),
        app("wps", "WPS Office", Category.WORK, listOf("cn.wps.moffice_eng", "cn.wps.moffice_i18n"), listOf("wps", "文档", "表格", "ppt", "pdf"),
            "全功能：顶栏搜本地与云文档，支持打开阅读、PDF 转 Word/图片、新建文档表格、导出分享与云同步；删除或覆盖重要文件前确认。"),
        app("tencent_docs", "腾讯文档", Category.WORK, listOf("com.tencent.docs"), listOf("腾讯文档"),
            "全功能：搜索在线文档/表格/收集表，支持内容读取整理、新建协作文档与权限查看。"),
        app("baidu_netdisk", "百度网盘", Category.WORK, listOf("com.baidu.netdisk", "com.baidu.netdisk.samsung"), listOf("百度网盘", "百度云", "网盘"),
            "全功能：顶栏搜文件名/按视频图片文档分类查看；支持保存分享链接、离线下载、查看传输列表与空间清理；删除文件或开通会员前确认。"),
        app("aliyun_drive", "阿里云盘", Category.WORK, listOf("com.alicloud.databox"), listOf("阿里云盘", "阿里网盘"),
            "全功能：顶栏搜索资源与相册备份，支持转存分享链接、查看文件夹与下载管理。"),
        app("quark_drive", "夸克网盘", Category.WORK, listOf("com.quark.browser"), listOf("夸克", "夸克网盘", "夸克浏览器", "夸克扫描"),
            "全功能：支持极速搜索、网盘文件转存与下载、PDF/证件拍照扫描转文档与 AI 总结；普通网页抓取优先无头 browser_agent。"),
        app("notion", "Notion", Category.WORK, listOf("notion.id"), listOf("notion"),
            "全功能：顶栏 Quick Search 直达任意页面/Database，支持新建页面、勾选待办、整理知识库结构。"),
        app("evernote", "印象笔记", Category.WORK, listOf("com.yinxiang", "com.evernote"), listOf("印象笔记", "evernote"),
            "全功能：搜索笔记本/标签/正文，支持新建笔记、清单待办与剪藏归档。"),
        app("youdaonote", "有道云笔记", Category.WORK, listOf("com.youdao.note"), listOf("有道云笔记"),
            "全功能：按目录/标签检索笔记，支持 Markdown 新建与语音转文字整理。"),
        app("qqmail", "QQ邮箱 / 网易邮箱大师", Category.WORK, listOf("com.tencent.androidqqmail", "com.netease.mail"), listOf("邮箱", "qq邮箱", "网易邮箱", "发邮件", "查邮件"),
            "全功能：顶栏按发件人/主题搜邮件，汇总未读重要邮件与附件要点；写邮件填好收件人、主题与正文后按用户指令直接发送。"),
        app("gmail", "Gmail / Outlook", Category.WORK, listOf("com.google.android.gm", "com.microsoft.office.outlook"), listOf("gmail", "outlook"),
            "全功能：Search mail 检索未读/星标邮件并提炼待办；Compose 写好回复后按用户指令直接发送。"),

        // =========================================================================
        // 7. 金融支付、银行与理财 (12 Apps)
        // =========================================================================
        app("alipay", "支付宝", Category.FINANCE, listOf("com.eg.android.AlipayGphone"), listOf("支付宝", "alipay", "花呗", "余额宝", "乘车码", "蚂蚁森林", "支付宝会员", "领积分", "赚积分"),
            "全功能：1) **领积分/赚积分标准闭环**（全程自主完成，绝不反问用户）：先 `app_open(app=\"支付宝\", query=\"会员积分\")` 直达「支付宝会员」（若未直达则点底栏「我的」→ 顶部「支付宝会员」或顶栏搜「支付宝会员」）；进页面后先点「全部领取 / 一键领取 / 每日签到」及浮动积分泡泡（弹出恭喜/奖励窗直接点「开心收下/知道了/×」关掉）；再点「赚积分」打开任务列表，按顺序逐个做完所有**免费任务**（每日签到、逛一逛、浏览15秒得积分、看一看、逛蚂蚁森林/芭芭农场/庄园、领券等）——列表有多行「去完成/去逛逛」时必用 `near_text` 绑定该免费任务标题；进入「浏览15秒/逛一逛」页面后缓慢下滑 2~3 次并穿插 `ui_navigate(action=\"wait\", duration_ms=5000)` 等足 15 秒看到「已完成/已领积分/返回领积分」再 `back` 返回任务列表点击「领取」，接着做下一个免费任务，自动跳过花钱/充值/理财/基金/借贷/办卡类任务！2) 其他功能：顶栏直搜「账单」「花呗」「快递」「乘车码」「医保码」「蚂蚁森林」；仅在真正付款、转账扣款前停下由用户确认。"),
        app("unionpay", "云闪付", Category.FINANCE, listOf("com.unionpay"), listOf("云闪付", "银行卡账单"),
            "全功能：顶部搜索直达银行卡余额查询、账单、乘车码与国补消费券；付款转账与申卡前必须用户确认。"),
        app("icbc", "中国工商银行", Category.FINANCE, listOf("com.icbc"), listOf("工商银行", "工行"),
            "全功能：仅辅助查余额/明细/网点/汇率（遇人脸/指纹/密码登录交由用户完成）；严禁未经确认执行转账、理财买入或贷款。"),
        app("ccb", "中国建设银行", Category.FINANCE, listOf("com.chinamworld.main"), listOf("建设银行", "建行"),
            "全功能：顶部搜索直达账户查询、明细、信用卡账单与网点预约；登录认证与任何资金划转交由用户亲自操作。"),
        app("abc", "中国农业银行", Category.FINANCE, listOf("com.android.bankabc"), listOf("农业银行", "农行"),
            "全功能：顶部搜索直达余额明细、信用卡与生活缴费；认证与资金交易必须交由用户确认。"),
        app("boc", "中国银行", Category.FINANCE, listOf("com.chinamworld.bocmbci"), listOf("中国银行", "中行", "结售汇"),
            "全功能：支持查询牌价汇率、账户明细与网点；认证及结售汇/转账交易严格交由用户确认。"),
        app("cmb", "招商银行", Category.FINANCE, listOf("cmb.pb"), listOf("招商银行", "招行", "掌上生活"),
            "全功能：顶栏搜索直达一卡通明细、朝朝宝、收支账单与信用卡还款查询；认证与资金操作严守用户确认。"),
        app("comm", "交通银行 / 平安口袋银行", Category.FINANCE, listOf("com.bankcomm.Bankcomm", "com.pingan.paces.ccms"), listOf("交通银行", "交行", "平安银行", "口袋银行"),
            "全功能：顶部搜索直达账单明细与积分优惠；涉及登录校验、转账与还款支付全部由用户确认。"),
        app("eastmoney", "东方财富", Category.FINANCE, listOf("com.eastmoney.android.berlin"), listOf("东方财富", "东财", "股吧", "查股票"),
            "全功能：顶栏搜股票代码/基金名查实时行情、K线、财报公告、资金流向与股吧热议；支持自选股管理；任何下单买卖交易必须严格停下由用户亲自操作。"),
        app("ths", "同花顺", Category.FINANCE, listOf("com.hexin.plat.android"), listOf("同花顺", "a股", "大盘", "基金"),
            "全功能：顶栏搜个股/板块/ETF 查实时涨跌、龙虎榜、研报与问财选股；严禁自动执行证券委托下单。"),
        app("xueqiu", "雪球", Category.FINANCE, listOf("com.xueqiu.android"), listOf("雪球"),
            "全功能：搜索标的看行情、财报与大V深度讨论帖，汇总多空核心论据。"),
        app("futu", "富途牛牛 / 通达信", Category.FINANCE, listOf("cn.futu.trader", "com.tdx.androidCC"), listOf("富途", "富途牛牛", "通达信", "美股", "港股"),
            "全功能：搜美股/港股/A股代码查盘前盘后实时行情、财务指标与新闻；严禁自动触发交易委托。"),

        // =========================================================================
        // 8. 音乐、音频与阅读 (10 Apps)
        // =========================================================================
        app("netease_music", "网易云音乐", Category.AUDIO_READ, listOf("com.netease.cloudmusic"), listOf("网易云", "网易云音乐", "云音乐"),
            "全功能：ui_compound_action 直搜歌名/歌手/歌单，切「单曲」点首条可播曲目播放；支持收藏红心、查评论区、切每日推荐/私人漫游与定时关闭；暂停切歌优先系统媒体控制。"),
        app("qq_music", "QQ音乐", Category.AUDIO_READ, listOf("com.tencent.qqmusic"), listOf("qq音乐"),
            "全功能：顶栏搜歌曲/歌手/歌词，点播单曲或歌单，支持音质选择、喜欢收藏、排行榜与睡眠定时。"),
        app("kugou", "酷狗音乐", Category.AUDIO_READ, listOf("com.kugou.android"), listOf("酷狗", "酷狗音乐"),
            "全功能：顶栏搜索播放单曲/电台/有声书，支持听歌识曲与歌单管理；自动跳过 VIP 推广弹窗。"),
        app("kuwo", "酷我音乐", Category.AUDIO_READ, listOf("cn.kuwo.player"), listOf("酷我", "酷我音乐"),
            "全功能：顶栏搜歌曲/相声评书/歌单直接播放与收藏。"),
        app("qishui", "汽水音乐", Category.AUDIO_READ, listOf("com.luna.music"), listOf("汽水音乐"),
            "全功能：沉浸式上下滑切歌、顶栏搜抖音热歌、红心收藏与歌单同步。"),
        app("ximalaya", "喜马拉雅", Category.AUDIO_READ, listOf("com.ximalaya.ting.android"), listOf("喜马拉雅", "听书", "播客", "有声书"),
            "全功能：顶栏搜有声书/播客/相声/财经专栏，支持选集、倍速、跳过片头片尾与定时关闭。"),
        app("weread", "微信读书", Category.AUDIO_READ, listOf("com.tencent.weread"), listOf("微信读书", "看书"),
            "全功能：顶栏搜书名/作者看推荐值与书评，支持加入书架、阅读翻页、AI 听书朗读与查划线笔记。"),
        app("fanqie", "番茄免费小说", Category.AUDIO_READ, listOf("com.dragon.read"), listOf("番茄小说", "番茄免费小说", "看小说"),
            "全功能：顶栏搜书名/分类榜单，加入书架、切换听书模式与章节目录；自动关闭激励广告弹窗。"),
        app("qimao", "七猫免费小说 / 起点读书", Category.AUDIO_READ, listOf("com.kmxs.reader", "com.qidian.QDReader"), listOf("七猫", "七猫小说", "起点", "起点读书"),
            "全功能：搜书名查评分榜、加入书架、切目录与听书朗读；充值打赏前确认。"),
        app("spotify", "Spotify / Apple Music", Category.AUDIO_READ, listOf("com.spotify.music", "com.apple.android.music"), listOf("spotify", "apple music"),
            "全功能：Search 搜曲目/艺人/播客播放，Your Library 管理播放列表与收藏。"),

        // =========================================================================
        // 9. AI 助手与开发者 / 浏览器工具 (10 Apps)
        // =========================================================================
        app("doubao", "豆包", Category.AI_BROWSER, listOf("com.larus.nova"), listOf("豆包"),
            "全功能：首页直接输入或切语音/拍照/生图/智能体频道，左上菜单查历史对话与创建新对话。"),
        app("deepseek_app", "DeepSeek", Category.AI_BROWSER, listOf("com.deepseek.chat"), listOf("deepseek"),
            "全功能：首页输入提问，按需勾选「深度思考(R1)」或「联网搜索」，左上角切换历史会话。"),
        app("kimi", "Kimi", Category.AI_BROWSER, listOf("com.moonshot.kimichat"), listOf("kimi"),
            "全功能：首页支持长文档上传、网址解读、联网搜索与深度研究，左上菜单管理会话。"),
        app("tongyi", "通义", Category.AI_BROWSER, listOf("com.aliyun.tongyi"), listOf("通义", "通义千问", "千问"),
            "全功能：首页对话/音视频速读(听悟)/生图/效率工具频道，支持历史记录检索。"),
        app("yuanbao", "腾讯元宝", Category.AI_BROWSER, listOf("com.tencent.hunyuan.app.chat"), listOf("腾讯元宝", "元宝"),
            "全功能：首页支持切换混元/DeepSeek 模型、微信公众号权威搜索与文档解析。"),
        app("chatgpt", "ChatGPT", Category.AI_BROWSER, listOf("com.openai.chatgpt"), listOf("chatgpt", "gpt"),
            "全功能：首页支持文本/图片/语音/搜索，顶栏切换模型版本，左侧栏管理历史与 Projects。"),
        app("claude_app", "Claude", Category.AI_BROWSER, listOf("com.anthropic.claude"), listOf("claude"),
            "全功能：首页对话/附件分析/Artifacts，左侧栏查看历史会话与 Projects。"),
        app("github_app", "GitHub", Category.AI_BROWSER, listOf("com.github.android"), listOf("github", "开源项目"),
            "全功能：优先用无头 browser_agent 直读仓库/README/Issues 更快；App 内支持 Search 仓库、查 Notifications、Star 收藏与审阅 PR/Issue。"),
        app("chrome", "Chrome / Edge 浏览器", Category.AI_BROWSER, listOf("com.android.chrome", "com.microsoft.emmx"), listOf("chrome", "谷歌浏览器", "edge", "浏览器"),
            "全功能：纯读网页/查资料/填表优先走无头 browser_agent（快 5-10 倍且不切屏）；必须用浏览器 App 时直接点顶部地址栏输入 URL 或搜索词，右上角管标签页与书签历史。"),
        app("uc_baidu", "百度 / UC / Via 浏览器", Category.AI_BROWSER, listOf("com.baidu.searchbox", "com.UCMobile", "mark.via"), listOf("百度", "百度app", "uc浏览器", "via"),
            "全功能：纯查资料优先无头 browser_agent；App 内直用顶栏搜索框，自动跳过开屏和信息流广告卡片。"),

        // =========================================================================
        // 10. 政务、快递、运营商与效率工具 (12 Apps)
        // =========================================================================
        app("12123", "交管12123", Category.GOV_UTIL, listOf("com.tmri.app.main"), listOf("交管12123", "12123", "查违章", "驾照分"),
            "全功能：首页查绑定机动车违法记录、驾驶证记分与年检到期；处理违章扣分与缴纳罚款前必须交由用户亲自确认。"),
        app("tax", "个人所得税", Category.GOV_UTIL, listOf("cn.gov.tax.its"), listOf("个人所得税", "个税", "退税"),
            "全功能：查询收入纳税明细、专项附加扣除与年度汇算进度；涉及实名认证与申报提交必须由用户亲自确认。"),
        app("medicare", "国家医保服务平台", Category.GOV_UTIL, listOf("cn.hsa.app"), listOf("医保", "国家医保", "医保码"),
            "全功能：首页直点「医保码」或查询个人医保账户余额、缴费与消费记录、异地就医备案状态。"),
        app("cainiao", "菜鸟", Category.GOV_UTIL, listOf("com.cainiao.wireless"), listOf("菜鸟", "菜鸟裹裹", "查快递", "取件码"),
            "全功能：首页直接展示全部待取/在途包裹、取件码与驿站位置；顶栏输单号查任意快递，支持预约上门寄件（下单前确认）。"),
        app("sf_express", "顺丰速运", Category.GOV_UTIL, listOf("com.sf.activity"), listOf("顺丰", "顺丰速运", "寄快递"),
            "全功能：查快递动态/预计送达时间、管理寄件地址与运费时效估算；提交上门取件下单前确认。"),
        app("carrier_cmcc", "中国移动 / 联通 / 电信", Category.GOV_UTIL, listOf("com.greenpoint.android.mc10086.activity", "com.sinovatech.unicom.ui", "com.ct.client"), listOf("中国移动", "10086", "中国联通", "中国电信", "查话费", "查流量"),
            "全功能：首页直接查看剩余话费、剩余流量、套餐详情与本月账单；充话费或办理变更套餐前严格由用户确认。"),
        app("weather_moji", "墨迹天气 / 彩云天气", Category.GOV_UTIL, listOf("com.moji.mjweather", "com.nowcasting.activity"), listOf("墨迹天气", "彩云天气", "降水预报"),
            "全功能：查当前温度、分钟级降水雷达、空气质量与未来 15 天预报；快速查天气优先走无头网络检索更快。"),
        app("capcut", "剪映", Category.GOV_UTIL, listOf("com.lemon.lv"), listOf("剪映", "剪视频", "视频剪辑"),
            "全功能：首页支持「开始创作」（选素材→剪辑/自动字幕/配乐/导出）、「剪同款」搜热门模板、草稿箱管理；导出前确认清晰度与帧率。"),
        app("meitu", "美图秀秀 / 醒图", Category.GOV_UTIL, listOf("com.mt.mtxx.mtxx", "com.xt.retouch"), listOf("美图秀秀", "醒图", "修图", "p图"),
            "全功能：首页进图片美化/人像美容/拼图/证件照/配方模板，选相册照片调整滤镜裁剪并保存。"),
        app("camscanner", "扫描全能王", Category.GOV_UTIL, listOf("com.intsig.camscanner"), listOf("扫描全能王", "扫描文档", "拍文档"),
            "全功能：首页相机扫描转高清 PDF/Word、OCR 提取文字与历史文档检索导出。"),
        app("dida", "滴答清单 / 番茄ToDo", Category.GOV_UTIL, listOf("cn.ticktick.task", "com.plan.kot32.tomatotime"), listOf("滴答清单", "番茄todo", "待办清单"),
            "全功能：看今天/收集箱待办、点「+」快速新建带提醒时间任务、开启番茄钟专注；也可直接用 Sol 内置长期目标与闪念盒。"),
        app("zheliban", "浙里办 / 粤省事 / 随申办", Category.GOV_UTIL, listOf("com.hanweb.android.zhejiang.activity", "com.tencent.wmpf"), listOf("浙里办", "粤省事", "随申办", "政务"),
            "全功能：顶部搜索框直搜具体办事事项（社保/公积金/证明开具），按指引查阅进度；实名提交前交由用户确认。"),

        // =========================================================================
        // 11. 医疗健康与运动健身 (6 Apps)
        // =========================================================================
        app("keep", "Keep", Category.HEALTH, listOf("com.gotokeep.keep"), listOf("keep", "健身", "跑步", "运动计划"),
            "全功能：顶栏搜训练课程（燃脂/拉伸/腹肌），切「运动」开启跑步骑行记录，「我的」看本周消耗与打卡统计。"),
        app("health_sport", "华为运动健康 / 小米运动健康", Category.HEALTH, listOf("com.huawei.health", "com.mi.health"), listOf("运动健康", "华为运动健康", "小米运动健康", "步数", "睡眠"),
            "全功能：首页直读今日步数、心率、睡眠评分、血氧与运动记录，整理健康趋势简报。"),
        app("haodf", "好大夫在线 / 微医", Category.HEALTH, listOf("com.haodf.android", "com.greenline.guahao"), listOf("好大夫", "微医", "挂号", "看病"),
            "全功能：搜疾病/城市/医院/科室，筛选三甲名医、看患者评价与出诊排班号源；提交预约挂号或问诊付款前严格由用户确认。"),
        app("dxy", "丁香医生", Category.HEALTH, listOf("cn.dxy.android.aspirin"), listOf("丁香医生", "查药品", "查症状"),
            "全功能：顶栏搜症状、疾病科普或药品说明书（用法用量/禁忌），汇总权威医学科普（并提示仅供参考，不适及时就医）。"),
        app("meiyou", "美柚", Category.HEALTH, listOf("com.lingan.seeyou"), listOf("美柚", "经期记录"),
            "全功能：记录与查看生理周期预测、健康提醒与日历视图。"),
        app("boohee", "薄荷健康", Category.HEALTH, listOf("com.boohee.one"), listOf("薄荷健康", "查热量", "卡路里"),
            "全功能：顶栏搜食物名称查精准热量与营养成分，记录三餐饮食与体重趋势。"),

        // =========================================================================
        // 12. 招聘求职、房产与汽车 (7 Apps)
        // =========================================================================
        app("boss", "BOSS直聘", Category.CAREER_AUTO, listOf("com.hpbr.bosszhipin"), listOf("boss直聘", "找工作", "招聘"),
            "全功能：顶栏搜岗位/公司，筛选城市、薪资、经验与「最新活跃」；汇总匹配岗位薪资与 JD 要求；「消息」查沟通记录；点击「立即沟通/发送简历」前先确认。"),
        app("zhilian", "智联招聘 / 前程无忧 / 猎聘", Category.CAREER_AUTO, listOf("com.zhaopin.social", "com.job.android", "com.lietou.mishu"), listOf("智联招聘", "前程无忧", "51job", "猎聘"),
            "全功能：搜索职位并按薪资/行业/规模筛选对比，整理高匹配职位清单；投递简历前先由用户确认。"),
        app("maimai", "脉脉", Category.CAREER_AUTO, listOf("com.taou.maimai"), listOf("脉脉", "职场口碑"),
            "全功能：顶栏搜公司名看真实员工评价、薪资爆料与加班口碑，汇总客观利弊参考。"),
        app("beike", "贝壳找房 / 链家 / 安居客", Category.CAREER_AUTO, listOf("com.lianjia.beike", "com.homelink.android", "com.anjuke.android.app"), listOf("贝壳", "贝壳找房", "链家", "安居客", "买房", "租房"),
            "全功能：切「二手房/新房/租房」，按区域/地铁/总价/户型/朝向筛选，对比挂牌均价、楼龄、物业与历史成交价；预约带看留电话前确认。"),
        app("dongchedi", "懂车帝", Category.CAREER_AUTO, listOf("com.ss.android.auto"), listOf("懂车帝", "选车", "车价", "落地价"),
            "全功能：顶栏搜车型查指导价、车主真实成交落地价、参数配置对比、实测续航油耗与车友圈优缺点；留电话询底价/预约试驾前严守用户确认。"),
        app("autohome", "汽车之家", Category.CAREER_AUTO, listOf("com.cubic.autohome"), listOf("汽车之家"),
            "全功能：搜车型对比参数配置、口碑评分、二手车保值率与论坛避坑帖；留手机号询价前确认。"),
        app("ev_apps", "特斯拉 / 小米汽车 / 蔚来 / 理想 / 比亚迪", Category.CAREER_AUTO, listOf("com.teslamotors.tesla", "com.xiaomi.car.app", "cn.com.weilai.app", "com.lixiang.android", "com.byd.aeri.caranywhere"), listOf("特斯拉", "小米汽车", "蔚来", "理想汽车", "比亚迪", "车控"),
            "全功能：查看车辆剩余电量续航、胎压、定位与充电桩；涉及解锁车门、开关空调/后备箱或远程启动等实体车控前必须经用户确认。"),

        // =========================================================================
        // 13. 教育学习与翻译 (6 Apps)
        // =========================================================================
        app("baicizhan", "百词斩 / 墨墨背单词", Category.EDUCATION, listOf("com.jiongji.andriod.card", "com.maimemo.android.momo"), listOf("百词斩", "墨墨背单词", "背单词"),
            "全功能：查看今日待学/待复习词数、切换词书计划、开始背词或查词典。"),
        app("duolingo", "多邻国", Category.EDUCATION, listOf("com.duolingo"), listOf("多邻国", "duolingo"),
            "全功能：查看连续打卡天数、当前语言课程进度并进入今日关卡练习。"),
        app("youdao_dict", "网易有道词典 / 欧路词典", Category.EDUCATION, listOf("com.youdao.dict", "com.eusoft.eudic"), listOf("有道词典", "欧路词典", "查单词"),
            "全功能：快速翻词/句子优先直接解答（0 App 跳转）；需在词典 App 内查柯林斯例句、生词本或拍照翻译时走顶栏直搜。"),
        app("chaoxing", "学习通 / 智慧树", Category.EDUCATION, listOf("com.chaoxing.mobile", "com.able.wisdomtree"), listOf("学习通", "超星", "智慧树"),
            "全功能：底栏切首页/消息/笔记/我，查看课程列表、作业截止时间与通知公告（遵守学术诚信，绝不代考刷课）。"),
        app("mooc", "中国大学MOOC / 得到", Category.EDUCATION, listOf("com.netease.edu.ucmooc", "com.luojilab.player"), listOf("mooc", "中国大学mooc", "得到"),
            "全功能：顶栏搜课程/听书专栏，支持加入学习、听音频与查课程笔记。"),
        app("zuoyebang", "作业帮 / 小猿搜题", Category.EDUCATION, listOf("com.baidu.homework", "com.fenbi.android.solar"), listOf("作业帮", "小猿搜题"),
            "全功能：支持知识点讲解、错题本整理与口算练习辅导。"),

        // =========================================================================
        // 14. 系统核心应用与热门游戏 (9 Apps)
        // =========================================================================
        app("sys_settings", "系统设置", Category.SYSTEM_GAME, listOf("com.android.settings"), listOf("设置", "系统设置", "WiFi设置", "蓝牙设置", "省电"),
            "全功能：优先用 sys_action 零 Token 直控亮度/音量/蓝牙/WiFi/免打扰！若必须进系统设置，直接点顶部搜索框输入「无障碍/通知/默认应用/电池/存储/深色模式」一步直达，绝不盲翻十层菜单！"),
        app("sys_phone", "电话与通讯录", Category.SYSTEM_GAME, listOf("com.android.dialer", "com.google.android.dialer", "com.android.contacts"), listOf("电话", "拨号", "通讯录", "联系人", "通话记录"),
            "全功能：查联系人优先系统直通 API；支持查最近通话、搜联系人、新建联系人；实际外呼拨号或删除联系人前先确认。"),
        app("sys_sms", "短信", Category.SYSTEM_GAME, listOf("com.android.mms", "com.google.android.apps.messaging"), listOf("短信", "查验证码", "收件箱"),
            "全功能：顶部搜索按发件人/关键词查最新短信与快递/验证码；发送短信或删除前确认。"),
        app("sys_camera_gallery", "相机与相册", Category.SYSTEM_GAME, listOf("com.android.camera", "com.google.android.apps.photos", "com.miui.gallery", "com.coloros.gallery3d"), listOf("相机", "拍照", "相册", "图库"),
            "全功能：相机支持切换拍照/录像/人像/前置；相册支持按时间/相册/人物搜索、查看截图与分享。"),
        app("sys_clock_calendar", "时钟闹钟与日历", Category.SYSTEM_GAME, listOf("com.android.deskclock", "com.google.android.deskclock", "com.android.calendar", "com.google.android.calendar"), listOf("闹钟", "计时器", "倒计时", "日历", "日程"),
            "全功能：设闹钟/倒计时/查日程优先用 sys_action 或原生 Intent 一步直达，毫秒级完成无需手点滚轮！"),
        app("sys_files", "文件管理", Category.SYSTEM_GAME, listOf("com.android.documentsui", "com.google.android.apps.nbu.files", "com.android.fileexplorer"), listOf("文件管理", "下载文件夹", "清理存储"),
            "全功能：按文档/图片/安装包/Download 分类检索或顶栏搜文件名，按用户指示直接完成整理操作。"),
        app("game_board_chess", "天天棋牌 / 经典棋盘对弈", Category.SYSTEM_GAME,
            listOf("com.qqgame.happychinesechess", "com.tencent.tmgp.qqchess", "com.cnvcs.chinesechess"),
            listOf("楚河", "汉界", "下棋", "残局", "对弈"),
            "全功能：端侧棋盘视觉与搜索引擎会自动标定 9×10 交叉点、识别双色棋子并给出合法推荐走法与精确 (fromX,fromY)→(toX,toY) 坐标！直接用 ui_tap_sequence 两步连点完成选子与落子，随后 wait(1800) 等对手应招持续对弈；如用户指定具体着法直接对照列X/行Y坐标落子；绝不盲点棋盘中心，绝不触碰充值。"),
        app("game_jcc", "金铲铲之战", Category.SYSTEM_GAME, listOf("com.tencent.jkchess"), listOf("金铲铲", "铲铲", "云顶", "下棋"),
            "全功能：自动激活金铲铲专精策略包（阵容规划、经济利息、D牌节奏、海克斯/装备决策与局内实时操作），绝不触碰点券充值。"),
        app("game_hok_pubg", "王者荣耀 / 和平精英", Category.SYSTEM_GAME, listOf("com.tencent.tmgp.sgame", "com.tencent.tmgp.pubgmhd"), listOf("王者荣耀", "王者", "和平精英", "吃鸡"),
            "全功能：进入对局按需切 realtime_play 60Hz 实时手眼操控，大厅领免费奖励/查战绩/改出装可直接完成，严禁触碰任何充值点券入口。"),
        app("game_genshin_cards", "原神 / 崩坏星穹铁道 / 欢乐斗地主", Category.SYSTEM_GAME, listOf("com.miHoYo.Yuanshen", "com.miHoYo.hkrpg", "com.qqgame.hlddz"), listOf("原神", "崩铁", "星穹铁道", "斗地主", "欢乐斗地主"),
            "全功能：日常委托/自动战斗/打牌策略按场景智能切换，视觉识别关键按钮与手牌状态，严禁触碰充值抽卡付费界面。"),

        // =========================================================================
        // 15. GLOBAL AMERICAS & EUROPE MAINSTREAM APPS (US / UK / EU / LATAM)
        // =========================================================================
        app("global_amazon_ebay_walmart", "Amazon / eBay / Walmart / Target", Category.ECOMMERCE,
            listOf("com.amazon.mShop.android.shopping", "com.ebay.mobile", "com.walmart.android", "com.target.ui"),
            listOf("amazon", "ebay", "walmart", "target", "亚马逊"),
            "Full lifecycle: deep-link search -> skip Sponsored slots -> filter Prime/rating/price -> compare specs, delivery ETA, and seller reviews -> stop strictly before Place Order / Pay."),
        app("global_uber_lyft_bolt", "Uber / Lyft / Bolt / Waze", Category.TRAVEL,
            listOf("com.ubercab", "me.lyft.android", "ee.mtakso.client", "com.waze"),
            listOf("uber", "lyft", "bolt", "waze", "优步"),
            "Full lifecycle: set destination -> compare ride tiers (UberX/Comfort/Green) & ETA -> confirm with user strictly before tapping Confirm Ride / Request."),
        app("global_doordash_ubereats_deliveroo", "DoorDash / Uber Eats / Instacart / Deliveroo / Glovo", Category.LOCAL_LIFE,
            listOf("com.dd.doordash", "com.ubercab.eats", "com.instacart.client", "com.deliveroo.orderapp", "com.glovo"),
            listOf("doordash", "uber eats", "ubereats", "instacart", "deliveroo", "glovo"),
            "Full lifecycle: verify delivery address -> search dish/store -> filter by rating & delivery fee -> inspect menu & subtotal/fees -> stop strictly before Place Order / Pay."),
        app("global_airbnb_booking_expedia", "Airbnb / Booking.com / Expedia / TripAdvisor", Category.TRAVEL,
            listOf("com.airbnb.android", "com.booking", "com.expedia.bookings", "com.tripadvisor.tripadvisor"),
            listOf("airbnb", "booking", "expedia", "tripadvisor", "爱彼迎"),
            "Full lifecycle: set city/dates/guests -> filter free cancellation, rating >= 4.7, total price incl. fees -> compare top 3 stays/flights -> confirm strictly before Reserve/Pay."),
        app("global_whatsapp_discord_slack", "WhatsApp / Discord / Slack / Signal / Messenger", Category.SOCIAL,
            listOf("com.whatsapp", "com.discord", "com.Slack", "org.thoughtcrime.securesms", "com.facebook.orca"),
            listOf("whatsapp", "discord", "slack", "signal", "messenger"),
            "Full lifecycle: search contact/channel -> summarize unread threads or draft reply cleanly -> verify recipient & confirm before sending sensitive messages or external links."),
        app("global_instagram_tiktok_x_reddit", "Instagram / TikTok / X (Twitter) / Reddit / LinkedIn", Category.SOCIAL,
            listOf("com.instagram.android", "com.zhiliaoapp.musically", "com.twitter.android", "com.reddit.frontpage", "com.linkedin.android"),
            listOf("instagram", "tiktok", "twitter", "reddit", "linkedin", "领英"),
            "Full lifecycle: deep-link search -> read posts, comments, or job listings cleanly -> summarize authentic insights -> confirm before publishing public posts/DMs."),
        app("global_notion_linear_figma_github", "Notion / Linear / Figma / GitHub / Jira", Category.WORK,
            listOf("notion.id", "com.linear.android", "com.figma.mirror", "com.github.android", "com.atlassian.android.jira.core"),
            listOf("notion", "linear", "figma", "github", "jira"),
            "Full lifecycle: prefer github_hub/API for GitHub repos/issues/PRs; in Notion/Linear/Jira search pages/issues, summarize status & blockers, confirm before destructive edits."),
        app("global_paypal_revolut_venmo_wise", "PayPal / Revolut / Venmo / Cash App / Wise", Category.FINANCE,
            listOf("com.paypal.android.p2pmobile", "com.revolut.revolut", "com.venmo", "com.squareup.cash", "com.transferwise.android"),
            listOf("paypal", "revolut", "venmo", "cash app", "wise"),
            "Read-only first (balances, FX rates, transaction lookup). NEVER auto-tap Send Money, Transfer, Withdraw, or Card Reveal without explicit user confirmation."),
        app("global_latam_mercadolibre_ifood", "Mercado Libre / Nubank / iFood / Rappi", Category.ECOMMERCE,
            listOf("com.mercadolibre", "com.nu.production", "br.com.brainweb.ifood", "com.grability.rappi"),
            listOf("mercado libre", "mercadolibre", "nubank", "ifood", "rappi"),
            "Full lifecycle: search products/restaurants/orders, compare ratings, shipping & total BRL/MXN/ARS price, stop strictly before checkout or Pix/card payment."),
        app("global_eu_vinted_zalando_blablacar", "Vinted / Zalando / BlaBlaCar / Trainline", Category.ECOMMERCE,
            listOf("fr.vinted", "de.zalando.mobile", "com.comuto", "com.thetrainline"),
            listOf("vinted", "zalando", "blablacar", "trainline"),
            "Full lifecycle: filter condition/size/route/price, inspect seller ratings or train fares, draft polite offers on Vinted, stop strictly before Buy/Pay."),

        // =========================================================================
        // 16. JAPAN & KOREA MAINSTREAM APPS (JP / KR)
        // =========================================================================
        app("jp_line_paypay", "LINE / PayPay / Yahoo! JAPAN", Category.SOCIAL,
            listOf("jp.naver.line.android", "jp.ne.paypay.android.app", "jp.co.yahoo.android.yjtop"),
            listOf("line", "paypay", "yahoo japan", "ヤフー", "ライン"),
            "Full lifecycle: LINE chat search & summary (confirm before sending); Yahoo! Japan news/weather/transit search; PayPay read-only balance/coupon check (never auto-pay)."),
        app("jp_mercari_rakuten_tabelog", "Mercari (メルカリ) / Rakuten (楽天市場) / Tabelog (食べログ) / Suica", Category.ECOMMERCE,
            listOf("com.kouzoh.mercari", "jp.co.rakuten.android", "com.kakaku.tabelog", "com.mobilesuica.msb.android"),
            listOf("mercari", "メルカリ", "rakuten", "楽天", "楽天市場", "tabelog", "食べログ", "suica"),
            "Full lifecycle: Mercari filter 販売中 & price/condition (polite Japanese negotiation draft allowed, confirm before 購入); Rakuten compare points+shipping; Tabelog check score >= 3.5 & hours."),
        app("kr_kakao_naver", "KakaoTalk / KakaoMap / KakaoT / Naver / Naver Map", Category.SOCIAL,
            listOf("com.kakao.talk", "net.daum.android.map", "com.kakao.taxi", "com.nhn.android.search", "com.nhn.android.nmap"),
            listOf("kakaotalk", "kakao", "카카오톡", "카카오맵", "카카오t", "naver", "네이버", "네이버지도"),
            "Full lifecycle: KakaoTalk chat lookup/draft (confirm before send); Naver/KakaoMap instant transit & POI search; KakaoT fare estimate (confirm before calling taxi)."),
        app("kr_coupang_baemin_karrot_toss", "Coupang (쿠팡) / Baemin (배달의민족) / Karrot (당근) / Toss (토스)", Category.ECOMMERCE,
            listOf("com.coupang.mobile", "com.sampleapp", "com.towneers.www", "viva.republica.toss"),
            listOf("coupang", "쿠팡", "baemin", "배달의민족", "배민", "karrot", "당근", "당근마켓", "toss", "토스"),
            "Full lifecycle: Coupang Rocket Delivery filter & review check; Baemin rating/delivery fee compare; Karrot local listings & polite chat draft; Toss read-only check (never auto-transfer)."),

        // =========================================================================
        // 17. SOUTHEAST ASIA, INDIA & EURASIA MAINSTREAM APPS (SEA / IN / RU)
        // =========================================================================
        app("sea_grab_gojek_foodpanda", "Grab / Gojek / Foodpanda / LINE MAN / Traveloka", Category.LOCAL_LIFE,
            listOf("com.grabtaxi.passenger", "com.gojek.app", "com.global.foodpanda.android", "com.linecorp.linemanth", "com.traveloka.android"),
            listOf("grab", "gojek", "foodpanda", "lineman", "traveloka"),
            "Full lifecycle: switch Transport/Food/Mart/Hotel tab cleanly, compare fares/promos/ETA, stop strictly before Book Ride or Place Order/Pay."),
        app("sea_shopee_lazada_tokopedia", "Shopee / Lazada / Tokopedia / Zalo / GCash", Category.ECOMMERCE,
            listOf("com.shopee.id", "com.shopee.sg", "com.shopee.my", "com.shopee.th", "com.shopee.vn", "com.shopee.ph", "com.lazada.android", "com.tokopedia.tkpd", "com.zing.zalo", "com.globe.gcash.android"),
            listOf("shopee", "虾皮", "lazada", "tokopedia", "zalo", "gcash"),
            "Full lifecycle: skip Ad listings, filter Mall/Preferred sellers & vouchers, compare total price incl. shipping, draft seller chat cleanly, stop strictly before Checkout/Pay."),
        app("in_flipkart_swiggy_zomato_paytm", "Flipkart / Swiggy / Zomato / Paytm / PhonePe / Ola", Category.ECOMMERCE,
            listOf("com.flipkart.android", "in.swiggy.android", "com.application.zomato", "net.one97.paytm", "com.phonepe.app", "com.olacabs.customer"),
            listOf("flipkart", "swiggy", "zomato", "paytm", "phonepe", "ola"),
            "Full lifecycle: compare ratings, bank offers, ETA & delivery fee; Paytm/PhonePe read-only balance/history (NEVER auto-trigger UPI PIN/Pay)."),
        app("eurasia_yandex_ozon_vk", "Yandex Go / Ozon / Wildberries / VK", Category.ECOMMERCE,
            listOf("ru.yandex.taxi", "ru.ozon.app.android", "com.wildberries.ru", "com.vkontakte.android"),
            listOf("yandex", "ozon", "wildberries", "vkontakte"),
            "Full lifecycle: search rides/goods/messages, compare price & pickup ETA, stop strictly before order confirmation or payment."),
    )

    // Exact per-package friendly Chinese app names (prevents grouped playbooks from mislabeling sibling apps!)
    private val exactPackageNames: Map<String, String> = mapOf(
        "com.tencent.tmgp.sgame" to "王者荣耀",
        "com.tencent.tmgp.pubgmhd" to "和平精英",
        "com.tencent.lolm" to "英雄联盟手游",
        "com.miHoYo.Yuanshen".lowercase() to "原神",
        "com.miHoYo.hkrpg".lowercase() to "崩坏：星穹铁道",
        "com.qqgame.hlddz" to "欢乐斗地主",
        "com.tencent.jkchess" to "金铲铲之战",
        "com.netease.party" to "蛋仔派对",
        "com.android.chrome" to "Chrome",
        "com.microsoft.emmx" to "Edge 浏览器",
        "org.mozilla.firefox" to "Firefox",
        "com.teslamotors.tesla" to "特斯拉",
        "com.xiaomi.car.app" to "小米汽车",
        "cn.com.weilai.app" to "蔚来",
        "com.lixiang.android" to "理想汽车",
        "com.byd.aeri.caranywhere" to "比亚迪王朝/海洋",
        "com.spotify.music" to "Spotify",
        "com.apple.android.music" to "Apple Music",
        "com.google.android.gm" to "Gmail",
        "com.microsoft.office.outlook" to "Outlook",
        "com.huawei.health" to "华为运动健康",
        "com.mi.health" to "小米运动健康",
        "com.greenpoint.android.mc10086.activity" to "中国移动",
        "com.sinovatech.unicom.ui" to "中国联通",
        "com.ct.client" to "中国电信",
        "com.hanweb.android.zhejiang.activity" to "浙里办",
        "com.tencent.wmpf" to "微信小程序",
        "com.wudaokou.hippo" to "盒马",
        "com.taobao.fresh" to "盒马",
        "com.amazon.mShop.android.shopping".lowercase() to "Amazon",
        "com.ebay.mobile" to "eBay",
        "com.walmart.android" to "Walmart",
        "com.target.ui" to "Target",
        "com.ubercab" to "Uber",
        "me.lyft.android" to "Lyft",
        "ee.mtakso.client" to "Bolt",
        "com.waze" to "Waze",
        "com.dd.doordash" to "DoorDash",
        "com.ubercab.eats" to "Uber Eats",
        "com.instacart.client" to "Instacart",
        "com.deliveroo.orderapp" to "Deliveroo",
        "com.glovo" to "Glovo",
        "com.airbnb.android" to "Airbnb",
        "com.booking" to "Booking.com",
        "com.expedia.bookings" to "Expedia",
        "com.whatsapp" to "WhatsApp",
        "com.discord" to "Discord",
        "com.slack" to "Slack",
        "com.instagram.android" to "Instagram",
        "com.zhiliaoapp.musically" to "TikTok",
        "com.twitter.android" to "X (Twitter)",
        "com.reddit.frontpage" to "Reddit",
        "com.linkedin.android" to "LinkedIn",
        "notion.id" to "Notion",
        "com.linear.android" to "Linear",
        "com.github.android" to "GitHub",
        "com.paypal.android.p2pmobile" to "PayPal",
        "com.revolut.revolut" to "Revolut",
        "com.venmo" to "Venmo",
        "com.mercadolibre" to "Mercado Libre",
        "jp.naver.line.android" to "LINE",
        "jp.ne.paypay.android.app" to "PayPay",
        "com.kouzoh.mercari" to "Mercari",
        "jp.co.rakuten.android" to "Rakuten",
        "com.kakaku.tabelog" to "Tabelog",
        "com.kakao.talk" to "KakaoTalk",
        "net.daum.android.map" to "KakaoMap",
        "com.nhn.android.search" to "Naver",
        "com.nhn.android.nmap" to "Naver Map",
        "com.coupang.mobile" to "Coupang",
        "com.towneers.www" to "Karrot",
        "viva.republica.toss" to "Toss",
        "com.grabtaxi.passenger" to "Grab",
        "com.gojek.app" to "Gojek",
        "com.lazada.android" to "Lazada",
        "com.tokopedia.tkpd" to "Tokopedia",
        "com.flipkart.android" to "Flipkart",
        "in.swiggy.android" to "Swiggy",
        "com.application.zomato" to "Zomato",
        "ru.yandex.taxi" to "Yandex Go",
        "ru.ozon.app.android" to "Ozon",
    )

    private val allPlaybooks: List<AppPlaybook> = PLAYBOOKS + SolExtendedAppAtlas.EXTENDED_PLAYBOOKS

    private val mergedExactPackageNames: Map<String, String> = buildMap {
        putAll(SolExtendedAppAtlas.EXTENDED_EXACT_PACKAGE_NAMES)
        putAll(exactPackageNames)
    }

    // Pre-indexed package -> AppPlaybook + pre-lowercased aliases for zero-allocation O(1) resolution
    private data class IndexedPlaybook(
        val pb: AppPlaybook,
        val lowerPkgs: List<String>,
        val lowerAliases: List<Pair<String, Boolean>>, // (alias, isAsciiAlphaNum)
    )

    private val indexedPlaybooks: List<IndexedPlaybook> = allPlaybooks.map { pb ->
        IndexedPlaybook(
            pb = pb,
            lowerPkgs = pb.packageHints.map { it.lowercase() },
            lowerAliases = pb.aliases.mapNotNull { raw ->
                val a = raw.trim().lowercase()
                // Skip overly generic standalone aliases that collide with everyday Chinese sentences
                if (a.isEmpty() || a in setOf("理想", "得到", "58", "设置", "相机", "相册", "时钟", "日历", "点点", "毒app")) {
                    return@mapNotNull null
                }
                val isAscii = a.all { it.code < 128 }
                a to isAscii
            },
        )
    }

    private val byPackage: Map<String, AppPlaybook> = buildMap {
        for (ip in indexedPlaybooks) {
            for (pkg in ip.lowerPkgs) {
                putIfAbsent(pkg, ip.pb)
            }
        }
    }

    private val FALLBACK_ECOMMERCE = Regex("""(?:买东西|购物车|下单|退货|退款|领券|旗舰店|秒杀)""")
    private val FALLBACK_LOCAL_LIFE = Regex("""(?:点餐|外卖|团购|奶茶|咖啡|餐厅|订座)""")
    private val FALLBACK_TRAVEL = Regex("""(?:机票|酒店|民宿|火车|动车|打车|导航|景点门票)""")
    private val FALLBACK_FINANCE = Regex("""(?:银行|转账|账单|理财|股票|基金|信用卡)""")
    private val FALLBACK_GOV_UTIL = Regex("""(?:挂号|问诊|医院|医保|违章|政务|快递单号)""")
    private val FALLBACK_CAREER_AUTO = Regex("""(?:简历|面试|租房|买房|看房|试驾|买车)""")

    /** Total number of individually modeled mainstream apps (460+ core + extended apps). */
    val totalCoveredAppsCount: Int = allPlaybooks.sumOf { pb ->
        pb.appName.split('/').size.coerceAtLeast(1)
    }

    /** Resolves an Android package name to its exact friendly Chinese app name, or null if unknown. */
    fun resolveAppName(packageName: String): String? {
        val lower = packageName.trim().lowercase()
        if (lower.isEmpty()) return null
        mergedExactPackageNames[lower]?.let { return it }
        byPackage[lower]?.let { return it.appName.substringBefore('/').trim() }
        return indexedPlaybooks.firstOrNull { ip -> ip.lowerPkgs.any { lower.contains(it) } }
            ?.pb?.appName?.substringBefore('/')?.trim()
    }

    /** Resolves a verified 1-step Android deep-link URI for direct in-app search (~300ms). */
    fun resolveDirectSearchUri(appNameOrPkg: String, query: String): String? =
        SolExtendedAppAtlas.resolveDirectSearchUri(appNameOrPkg, query)

    private fun containsWithAsciiBoundary(haystack: String, needle: String): Boolean {
        var from = 0
        while (true) {
            val idx = haystack.indexOf(needle, from)
            if (idx < 0) return false
            val beforeOk = idx == 0 || !haystack[idx - 1].isLetterOrDigit()
            val end = idx + needle.length
            val afterOk = end >= haystack.length || !haystack[end].isLetterOrDigit()
            if (beforeOk && afterOk) return true
            from = idx + 1
        }
    }

    /**
     * Matches up to [maxApps] exact mainstream App playbooks for [intent] + [currentPkg].
     * Returns empty list (`0 tokens`!) when no specific App is involved.
     */
    fun match(intent: String, currentPkg: String = "", maxApps: Int = 2): List<AppPlaybook> {
        val lowerIntent = intent.lowercase()
        val lowerPkg = currentPkg.trim().lowercase()
        val scored = ArrayList<Pair<Int, AppPlaybook>>()
        for (ip in indexedPlaybooks) {
            var score = 0
            if (lowerPkg.isNotEmpty() && ip.lowerPkgs.any { lowerPkg.contains(it) }) {
                score += 8
            }
            for ((alias, isAscii) in ip.lowerAliases) {
                val matched = if (isAscii) {
                    containsWithAsciiBoundary(lowerIntent, alias)
                } else {
                    lowerIntent.contains(alias)
                }
                if (matched) {
                    score += if (alias.length >= 2) 6 else 2
                }
            }
            if (score > 0) scored.add(score to ip.pb)
        }
        return scored.sortedByDescending { it.first }.take(maxApps).map { it.second }
    }

    /**
     * Formats matched App full-lifecycle playbooks for Turn-0 progressive disclosure.
     * Falls back cleanly to a category archetype guide ONLY if an unfamiliar third-party app is open.
     */
    fun formatPlaybookBlock(intent: String, currentPkg: String = ""): String {
        val hits = match(intent, currentPkg, maxApps = 2)
        if (hits.isNotEmpty()) {
            return buildString {
                appendLine("[Sol 全功能应用专家图谱（覆盖 ${totalCoveredAppsCount}+ 主流应用 · 按需精准注入）]")
                hits.forEach { pb ->
                    appendLine("• 【${pb.appName} · ${pb.category.labelZh}】${pb.fullGuide}")
                }
            }.trim()
        }
        // Lightweight universal category fallback when the user mentions an unlisted app category
        val fallbackCat = inferCategoryFallback(intent) ?: return ""
        return "[Sol 通用应用精通指南 · ${fallbackCat.labelZh}] ${fallbackCat.universalSop}"
    }

    private fun inferCategoryFallback(intent: String): Category? {
        val s = intent.lowercase()
        return when {
            FALLBACK_ECOMMERCE.containsMatchIn(s) -> Category.ECOMMERCE
            FALLBACK_LOCAL_LIFE.containsMatchIn(s) -> Category.LOCAL_LIFE
            FALLBACK_TRAVEL.containsMatchIn(s) -> Category.TRAVEL
            FALLBACK_FINANCE.containsMatchIn(s) -> Category.FINANCE
            FALLBACK_GOV_UTIL.containsMatchIn(s) -> Category.GOV_UTIL
            FALLBACK_CAREER_AUTO.containsMatchIn(s) -> Category.CAREER_AUTO
            else -> null
        }
    }
}
