/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.core.rsi

import ai.sol.next.core.hyper.SolHumanAntiRiskEngine
import java.util.Locale

/**
 * **Sol Next v9.5.4 — Pre-Summarized Mainstream App & Any-Behavior Adaptive RSI Skill Atlas**
 *
 * Designed specifically to achieve **1-shot direct execution WITHOUT overfitting**:
 *  1. **12 Universal Cross-App Behavior RSI Skills**: abstract *any* user goal (search/filter/compare,
 *     messaging/reply, content creation/publish, ride/navigation/ticketing, coupons/check-in,
 *     orders/logistics/after-sale, media playback, form filling, popup escape, Mini-Program/Web/Native
 *     game takeover, App-Clone preservation, payment/destructive parking) into semantic landmarks,
 *     adaptive fallback branches, and post-action verification checks — NEVER hardcoded brittle pixel scripts!
 *  2. **24 Mainstream App Fast-Path RSI Blueprints**: pre-compiled high-frequency Chinese & Global app
 *     shortcuts (WeChat / Clones / Mini-Programs, Douyin, Xiaohongshu, Taobao, JD, PDD, Meituan, Eleme,
 *     Alipay, Amap, BaiduMap, Didi, Ctrip, 12306, Bilibili, Weibo, Zhihu, NetEase Cloud Music, QQ Music,
 *     DingTalk, Feishu, WeCom, Xianyu, Browser/H5) with explicit UI-drift & A/B-test adaptation rules.
 *  3. **Zero-Bloat Progressive Disclosure**: injects ONLY the 1–2 exact matched skills (< 420 chars)
 *     for the active intent & package so prompts stay blazing fast while hitting the goal on step 1!
 */
object SolUniversalRsiSkillAtlas {

    data class UniversalBehaviorSkill(
        val id: String,
        val titleZh: String,
        val triggerRegex: Regex,
        val directGoalPlan: String,
        val adaptiveFallback: String,
        val verifyCheck: String,
    )

    data class MainstreamAppRsiSkill(
        val id: String,
        val appNameZh: String,
        val packages: Set<String>,
        val aliases: List<String>,
        val riskTier: SolHumanAntiRiskEngine.RiskTier,
        val oneShotRoute: String,
        val adaptiveGuard: String,
        val verifySignal: String,
    )

    /** 12 generalized cross-app behavioral archetypes that adapt dynamically to any layout/A-B test. */
    val UNIVERSAL_BEHAVIORS: List<UniversalBehaviorSkill> = listOf(
        UniversalBehaviorSkill(
            id = "rsi_search_compare",
            titleZh = "泛化搜索·筛选·比价",
            triggerRegex = Regex("""(搜|搜索|找|查|比价|最便宜|销量|好评|排序|筛选|商品|买|加购|search|find|compare|filter|sort)""", RegexOption.IGNORE_CASE),
            directGoalPlan = "直达顶部/放大镜搜索框输入核心关键词并提交；结果页按目标维度（销量/价格/好评/最新）筛选并跳过「广告」标记卡片。",
            adaptiveFallback = "若首页被弹窗或专题页遮挡，先关弹窗或切回首页/发现 Tab；若无搜索框，用语义相近入口（放大镜图标/发现/分类）替代，绝不死等固定控件名。",
            verifyCheck = "结果列表已刷新且出现与关键词匹配的目标卡片/价格/详情页。",
        ),
        UniversalBehaviorSkill(
            id = "rsi_message_reply",
            titleZh = "泛化消息·找人·回复转发",
            triggerRegex = Regex("""(发消息|发微信|回复|回消息|转发|发给|告诉|联系|群里|私信|聊天|message|reply|chat|send\s+to)""", RegexOption.IGNORE_CASE),
            directGoalPlan = "若已在目标会话直接聚焦输入框写入并发送；否则用顶栏搜索精确匹配联系人/群名进入对话，核对头像/昵称一致后再操作。",
            adaptiveFallback = "若联系人重名或未命中，尝试切换「聊天记录/通讯录/群聊」分组；若为微信分身，保持当前分身窗口原地操作，切勿重新 open_app 覆盖主应用。",
            verifyCheck = "发送后气泡出现在聊天记录底部且无红色感叹号失败标记。",
        ),
        UniversalBehaviorSkill(
            id = "rsi_create_publish",
            titleZh = "泛化创作·图文视频发布",
            triggerRegex = Regex("""(发布|发笔记|发小红书|发抖音|发微博|发朋友圈|发动态|发视频|发图文|投稿|post|publish|upload)""", RegexOption.IGNORE_CASE),
            directGoalPlan = "定位底部「+」或创作入口→选相册最新素材→下一步→分别填入标题、正文与话题标签→核对可见范围后发布。",
            adaptiveFallback = "若发布页弹出权限/草稿恢复/模板推荐弹窗，先关掉或选「不保存/继续」；若按钮文案因版本改名（如「下一步/继续/去发布」），按语义位置自适应点击。",
            verifyCheck = "出现发布成功/上传进度条或回到主页动态流。",
        ),
        UniversalBehaviorSkill(
            id = "rsi_travel_nav",
            titleZh = "泛化导航·打车·订票出行",
            triggerRegex = Regex("""(导航|去哪|路线|打车|叫车|高铁|火车|机票|航班|酒店|车次|12306|滴|高德|携程|navigate|route|flight|train|hotel)""", RegexOption.IGNORE_CASE),
            directGoalPlan = "核对起点/定位与日期→输入精确目的地/站点→对比耗时、票价、余票与退改规则；纯导航可直接开始，打车下单/锁座付款前停在确认页。",
            adaptiveFallback = "若定位偏差先点重新定位或手动填出发地；若日期选择器样式变化，优先点选可见日历格子而非硬滑。",
            verifyCheck = "已展示准确路线/车次列表或安全停留在确认叫车/支付前页面。",
        ),
        UniversalBehaviorSkill(
            id = "rsi_checkin_coupon",
            titleZh = "泛化签到·领券·清任务",
            triggerRegex = Regex("""(签到|领券|神券|红包|补贴|领金币|做任务|积分|抽奖|打卡|check.?in|coupon|reward)""", RegexOption.IGNORE_CASE),
            directGoalPlan = "直达「我的/福利/领券中心」→依次点按「立即领取/签到/去完成」→遇到跳转浏览页按倒计时或返回继续下一项。",
            adaptiveFallback = "营销页布局高频变动，绝不依赖固定顺序或固定坐标；优先依据按钮语义动词（「领/签/收下/开心收下」）动态推进，遇到诱导开会员/付费立即关闭。",
            verifyCheck = "按钮变为「已领取/已签到/明日再来」或弹出到账提示。",
        ),
        UniversalBehaviorSkill(
            id = "rsi_order_logistics",
            titleZh = "泛化订单·物流·售后查单",
            triggerRegex = Regex("""(订单|物流|快递|发货|到哪了|退货|退款|售后|发票|收货|order|track|refund|invoice)""", RegexOption.IGNORE_CASE),
            directGoalPlan = "底栏「我的」→「全部订单/待收货」→匹配目标订单进入详情或物流轨迹，读取最新节点与单号直接汇总。",
            adaptiveFallback = "若订单多，使用订单页内搜索框按商品名检索；退款/取消订单等变更操作停在最终提交前由用户确认。",
            verifyCheck = "读取到具体快递状态、时间节点或完整订单明细。",
        ),
        UniversalBehaviorSkill(
            id = "rsi_media_control",
            titleZh = "泛化影音·听歌·看剧播控",
            triggerRegex = Regex("""(播放|听歌|放一首|看剧|追剧|选集|倍速|清晰度|收藏|点赞|三连|切歌|play|music|video|episode)""", RegexOption.IGNORE_CASE),
            directGoalPlan = "顶部搜歌名/剧名→点匹配单曲或正片播放→按需调选集/倍速/清晰度/收藏，遇到会员弹窗自动关闭。",
            adaptiveFallback = "若正片需 VIP 或下架，汇报可用免费源或试看状态，绝不自动开通会员扣费。",
            verifyCheck = "播放器进入播放状态或已切换至目标集数/倍速。",
        ),
        UniversalBehaviorSkill(
            id = "rsi_form_fill",
            titleZh = "泛化表单填写·提交复核",
            triggerRegex = Regex("""(填写|表单|报名|申请|提交|预约|登记|请假|报销|审批|form|fill|register|submit)""", RegexOption.IGNORE_CASE),
            directGoalPlan = "逐项识别标签与输入框对应关系→填入准确信息→下拉/日期选项目标值→提交前复核全部必填项。",
            adaptiveFallback = "若某字段被键盘遮挡，轻滑页面露出再填；遇到外部正式提交/签约/授权前先向用户确认。",
            verifyCheck = "全部必填项已回显正确值且无红色校验报错。",
        ),
        UniversalBehaviorSkill(
            id = "rsi_popup_escape",
            titleZh = "泛化弹窗清理·防卡死自愈",
            triggerRegex = Regex("""(关掉|关闭弹窗|跳过|广告|卡住|去广告|dismiss|popup|skip)""", RegexOption.IGNORE_CASE),
            directGoalPlan = "优先点选明确关闭/跳过语义控件（「跳过/关闭/暂不/以后再说/我知道了/×」），若两轮界面未变则尝试返回或轻滑脱困。",
            adaptiveFallback = "若为图片型「×」无文字，结合 OCR/视觉右上角或底部居中关闭图标坐标点击，绝不误点全屏推广按钮。",
            verifyCheck = "遮挡层消失、底层业务界面恢复可交互。",
        ),
        UniversalBehaviorSkill(
            id = "rsi_game_canvas",
            titleZh = "小程序·网页·原生游戏接管",
            triggerRegex = Regex("""(游戏|小游戏|小程序|网页游戏|h5|玩一局|帮我玩|代玩|托管|过关|闯关|消消乐|合成|下棋|跳一跳|2048|跑酷|塔防|game|minigame)""", RegexOption.IGNORE_CASE),
            directGoalPlan = "原地留在当前游戏画面（禁止 open_app/home），结合 0..1000 网格视觉与 OCR 使用 ui_click(x,y) / ui_gesture / ui_tap_sequence 连续推进至本局完成。",
            adaptiveFallback = "遇广告复活/氪金充值直接跳过或放弃复活；避开右上角小程序关闭胶囊(x>=835,y<=115)与浏览器地址栏；连续两帧静止时自动点继续/领取/下一关。",
            verifyCheck = "画面持续产生推进变化直至出现胜利/通关/结算界面或用户收回控制权。",
        ),
        UniversalBehaviorSkill(
            id = "rsi_app_clone",
            titleZh = "应用分身·多开原地保活",
            triggerRegex = Regex("""(分身|双开|小号|工作微信|第二个微信|clone|dual)""", RegexOption.IGNORE_CASE),
            directGoalPlan = "直接在当前前台分身窗口内执行接管与读取，禁止通过主用户包名重启覆盖分身进程。",
            adaptiveFallback = "若需查找分身消息，同步支持跨 Profile 通知与 RemoteInput 快速回复。",
            verifyCheck = "整个任务期间前台始终保持在目标分身窗口内。",
        ),
        UniversalBehaviorSkill(
            id = "rsi_payment_parking",
            titleZh = "支付·转账·高危操作安全停泊",
            triggerRegex = Regex("""(支付|付款|转账|下单|结算|红包|买单|充值|删除|注销|pay|checkout|transfer|delete)""", RegexOption.IGNORE_CASE),
            directGoalPlan = "极速完成选品、核价、选规格、填地址/收款人等全部前置步骤，稳稳停泊在最终确认按钮前一步。",
            adaptiveFallback = "若任何按钮触发免密扣款、确认支付、发红包或永久删除，立即触发人工确认闸门，绝不越权点击。",
            verifyCheck = "停在清晰可见金额/对象的最终确认界面并向用户汇报关键信息。",
        ),
    )

    /** 24 high-frequency mainstream app RSI fast-paths (zero overfitting — landmark + branch based!). */
    val MAINSTREAM_APP_SKILLS: List<MainstreamAppRsiSkill> = listOf(
        MainstreamAppRsiSkill(
            id = "app_wechat", appNameZh = "微信 / 微信分身 / 小程序",
            packages = setOf("com.tencent.mm"), aliases = listOf("微信", "wechat", "小程序", "朋友圈", "公众号", "微信分身"),
            riskTier = SolHumanAntiRiskEngine.RiskTier.STRICT_ANTI_BOT,
            oneShotRoute = "聊天找人走顶栏放大镜直搜；小程序游戏原地视觉坐标接管；朋友圈在「发现→朋友圈」；分身窗口绝不重新 open_app。",
            adaptiveGuard = "小程序内严禁点右上角关闭胶囊(x>=835,y<=115)；发消息/转账/发红包前务必核对对方昵称并遵循确认规则。",
            verifySignal = "消息发出可见或小程序游戏持续推进/完成。",
        ),
        MainstreamAppRsiSkill(
            id = "app_douyin", appNameZh = "抖音 / 抖音极速版",
            packages = setOf("com.ss.android.ugc.aweme", "com.ss.android.ugc.aweme.lite"), aliases = listOf("抖音", "douyin"),
            riskTier = SolHumanAntiRiskEngine.RiskTier.STRICT_ANTI_BOT,
            oneShotRoute = "右上角放大镜直搜并按综合/视频/用户/商品切换；发布作品走底栏「+→相册→下一步→填标题发布」。",
            adaptiveGuard = "关闭青少年/升级/直播推荐弹窗；评论、关注、下单前放慢人手节律防风控滑块。",
            verifySignal = "视频页/搜索页/发布进度条正常呈现且无验证码拦截。",
        ),
        MainstreamAppRsiSkill(
            id = "app_xhs", appNameZh = "小红书",
            packages = setOf("com.xingin.xhs"), aliases = listOf("小红书", "xhs", "rednote"),
            riskTier = SolHumanAntiRiskEngine.RiskTier.STRICT_ANTI_BOT,
            oneShotRoute = "右上放大镜直搜并筛选「最新/最多点赞/图文/视频」；发笔记走底栏「+→选最新素材→下一步→标题+正文+话题→发布笔记」。",
            adaptiveGuard = "若出现模板推荐/草稿恢复先点继续或跳过；搜索与翻页保持自然人类间隔避免风控校验。",
            verifySignal = "笔记详情加载完整或笔记发布成功。",
        ),
        MainstreamAppRsiSkill(
            id = "app_taobao", appNameZh = "淘宝 / 天猫",
            packages = setOf("com.taobao.taobao", "com.tmall.wireless"), aliases = listOf("淘宝", "天猫", "taobao"),
            riskTier = SolHumanAntiRiskEngine.RiskTier.STRICT_ANTI_BOT,
            oneShotRoute = "顶部搜索栏直搜→切「销量/价格/天猫」筛选并跳过广告标→进详情查券后价/规格/评价；查单走底栏「我的淘宝」。",
            adaptiveGuard = "淘宝风控对 0ms 粘贴+秒点极敏感，搜索输入后自然停顿 130–200ms 再点搜索，滑动用弧线；下单付款前停泊确认。",
            verifySignal = "比价/加购/物流清晰展示且无滑块风控。",
        ),
        MainstreamAppRsiSkill(
            id = "app_jd", appNameZh = "京东",
            packages = setOf("com.jingdong.app.mall"), aliases = listOf("京东", "jd"),
            riskTier = SolHumanAntiRiskEngine.RiskTier.STRICT_ANTI_BOT,
            oneShotRoute = "顶栏直搜→优先勾选「京东自营」按销量/价格筛选→核对到手价与次日达；查单走「我的→我的订单」。",
            adaptiveGuard = "关闭首页大促浮窗与签到弹窗；结算付款前停泊确认。",
            verifySignal = "自营规格与价格/物流状态核实完毕。",
        ),
        MainstreamAppRsiSkill(
            id = "app_pdd", appNameZh = "拼多多",
            packages = setOf("com.xunmeng.pinduoduo"), aliases = listOf("拼多多", "pdd", "百亿补贴"),
            riskTier = SolHumanAntiRiskEngine.RiskTier.STRICT_ANTI_BOT,
            oneShotRoute = "顶栏搜索或直入「百亿补贴」频道→按销量/价格排序避开引流低价 SKU→查单走「个人中心→我的订单」。",
            adaptiveGuard = "自动关闭转盘/现金大转盘/助力弹窗；高风控敏感，保持自然点击偏移与人类节律。",
            verifySignal = "准确读出真实 SKU 价格或订单状态。",
        ),
        MainstreamAppRsiSkill(
            id = "app_meituan", appNameZh = "美团 / 美团外卖",
            packages = setOf("com.sankuai.meituan", "com.sankuai.meituan.takeoutnew"), aliases = listOf("美团", "美团外卖", "外卖"),
            riskTier = SolHumanAntiRiskEngine.RiskTier.STRICT_ANTI_BOT,
            oneShotRoute = "先核对顶部收货地址→进外卖/团购频道搜索→按好评/销量/配送费对比神券后实付→选好菜品停在提交订单前。",
            adaptiveGuard = "关闭神券膨胀/会员续费弹窗；提交订单付款前严格交由用户确认。",
            verifySignal = "已核对起送价、配送费与预计送达时间。",
        ),
        MainstreamAppRsiSkill(
            id = "app_eleme", appNameZh = "饿了么",
            packages = setOf("me.ele"), aliases = listOf("饿了么", "eleme"),
            riskTier = SolHumanAntiRiskEngine.RiskTier.STRICT_ANTI_BOT,
            oneShotRoute = "核对左上地址→顶栏搜索店铺/美食→对比评分与满减红包→选餐后停在结算页前。",
            adaptiveGuard = "关闭吃货卡推广弹窗；付款前停泊确认。",
            verifySignal = "餐品与优惠后实付核对清晰。",
        ),
        MainstreamAppRsiSkill(
            id = "app_alipay", appNameZh = "支付宝",
            packages = setOf("com.eg.android.AlipayGphone"), aliases = listOf("支付宝", "alipay"),
            riskTier = SolHumanAntiRiskEngine.RiskTier.STRICT_ANTI_BOT,
            oneShotRoute = "顶部全局搜索直达「账单/快递/乘车码/小程序/生活缴费」；小程序游戏原地视觉接管。",
            adaptiveGuard = "只读查账单/物流可直接执行；任何转账、付款、理财买卖必须交由用户亲自确认。",
            verifySignal = "目标服务页或账单信息展示完毕。",
        ),
        MainstreamAppRsiSkill(
            id = "app_amap", appNameZh = "高德地图",
            packages = setOf("com.autonavi.minimap"), aliases = listOf("高德", "高德地图", "amap"),
            riskTier = SolHumanAntiRiskEngine.RiskTier.MODERATE_SOCIAL,
            oneShotRoute = "顶栏搜索目的地→选准确 POI→点「路线」切驾车/公交/步行/打车→纯导航可直接开始，打车下单前停泊确认。",
            adaptiveGuard = "关闭运营活动弹窗；同名地点按距离/城市区县核对。",
            verifySignal = "路线耗时、里程或导航界面已就绪。",
        ),
        MainstreamAppRsiSkill(
            id = "app_baidumap", appNameZh = "百度地图",
            packages = setOf("com.baidu.BaiduMap"), aliases = listOf("百度地图"),
            riskTier = SolHumanAntiRiskEngine.RiskTier.MODERATE_SOCIAL,
            oneShotRoute = "顶栏搜目的地→点「到这去」对比路线时间与拥堵→开始导航或停在打车确认页。",
            adaptiveGuard = "自动忽略语音包/会员促销弹层。",
            verifySignal = "准确路线方案或导航已启动。",
        ),
        MainstreamAppRsiSkill(
            id = "app_didi", appNameZh = "滴滴出行",
            packages = setOf("com.sdu.didi.psnger"), aliases = listOf("滴滴", "滴滴出行", "打车"),
            riskTier = SolHumanAntiRiskEngine.RiskTier.STRICT_ANTI_BOT,
            oneShotRoute = "核对绿色上车点→点「你要去哪儿」输入目的地→对比快车/特惠预估价→停在「呼叫快车」前交由用户确认。",
            adaptiveGuard = "严禁自动确认扣费/呼叫付费行程，务必停在最终确认页。",
            verifySignal = "起点、终点与预估车费清晰呈现。",
        ),
        MainstreamAppRsiSkill(
            id = "app_12306", appNameZh = "铁路 12306",
            packages = setOf("com.MobileTicket"), aliases = listOf("12306", "铁路12306", "高铁", "火车票"),
            riskTier = SolHumanAntiRiskEngine.RiskTier.STRICT_ANTI_BOT,
            oneShotRoute = "选出发站/到达站与日期→勾选「只看高铁/动车」→查二等座/一等座余票与耗时；锁座付款前停泊确认。",
            adaptiveGuard = "12306 风控极严格，切勿高频连刷查询，保持自然人类点击与合理间隔。",
            verifySignal = "完整余票与车次时刻已清晰汇总。",
        ),
        MainstreamAppRsiSkill(
            id = "app_ctrip", appNameZh = "携程旅行",
            packages = setOf("ctrip.android.view"), aliases = listOf("携程", "ctrip", "机票", "酒店"),
            riskTier = SolHumanAntiRiskEngine.RiskTier.STRICT_ANTI_BOT,
            oneShotRoute = "首页直入机票/酒店/火车票频道→设城市与日期→按价格/评分/直飞筛选对比含税总价与免费取消政策。",
            adaptiveGuard = "避开默认勾选的保险/加速包，付款前停泊确认。",
            verifySignal = "机票/酒店含税总价与退改规则明确。",
        ),
        MainstreamAppRsiSkill(
            id = "app_bilibili", appNameZh = "哔哩哔哩 (B站)",
            packages = setOf("tv.danmaku.bili", "com.bilibili.app.in"), aliases = listOf("b站", "哔哩哔哩", "bilibili"),
            riskTier = SolHumanAntiRiskEngine.RiskTier.MODERATE_SOCIAL,
            oneShotRoute = "顶栏搜索→切综合/番剧/UP主并按播放量或最新发布筛选→播放页控选集/倍速/清晰度/评论热评。",
            adaptiveGuard = "跳过开屏广告与青少年/大会员提示。",
            verifySignal = "目标视频已播放或热评/要点已提取。",
        ),
        MainstreamAppRsiSkill(
            id = "app_weibo", appNameZh = "微博",
            packages = setOf("com.sina.weibo"), aliases = listOf("微博", "热搜", "weibo"),
            riskTier = SolHumanAntiRiskEngine.RiskTier.STRICT_ANTI_BOT,
            oneShotRoute = "底栏「发现」看实时热搜榜或顶栏直搜关键词切「实时/热门」；发微博/评论前核对文案。",
            adaptiveGuard = "跳过信息流推广与开屏广告；翻页节奏自然避免触发微博安全验证。",
            verifySignal = "热搜或目标动态信息提取完毕。",
        ),
        MainstreamAppRsiSkill(
            id = "app_zhihu", appNameZh = "知乎",
            packages = setOf("com.zhihu.android"), aliases = listOf("知乎", "zhihu"),
            riskTier = SolHumanAntiRiskEngine.RiskTier.MODERATE_SOCIAL,
            oneShotRoute = "顶栏直搜问题/话题→切「综合/热榜/盐选外免费回答」→提炼高赞核心论点与数据。",
            adaptiveGuard = "自动避开付费盐选截断页，优先阅读完整免费高赞回答。",
            verifySignal = "高赞核心观点与结论已提炼。",
        ),
        MainstreamAppRsiSkill(
            id = "app_netease_music", appNameZh = "网易云音乐",
            packages = setOf("com.netease.cloudmusic"), aliases = listOf("网易云", "网易云音乐"),
            riskTier = SolHumanAntiRiskEngine.RiskTier.MODERATE_SOCIAL,
            oneShotRoute = "顶栏搜歌名/歌手/歌单→点目标单曲直接播放或收藏→播控与切歌优先系统媒体指令零延迟。",
            adaptiveGuard = "跳过黑胶 VIP 与直播推广浮层。",
            verifySignal = "目标歌曲进入播放状态。",
        ),
        MainstreamAppRsiSkill(
            id = "app_qqmusic", appNameZh = "QQ 音乐",
            packages = setOf("com.tencent.qqmusic"), aliases = listOf("qq音乐", "qqmusic"),
            riskTier = SolHumanAntiRiskEngine.RiskTier.MODERATE_SOCIAL,
            oneShotRoute = "顶栏搜歌名/歌手→点击播放或加入歌单→支持切歌/暂停/收藏。",
            adaptiveGuard = "跳过绿钻/扑通弹窗，不自动开通会员。",
            verifySignal = "目标歌曲已开始播放。",
        ),
        MainstreamAppRsiSkill(
            id = "app_dingtalk", appNameZh = "钉钉",
            packages = setOf("com.alibaba.android.rimet"), aliases = listOf("钉钉", "dingtalk"),
            riskTier = SolHumanAntiRiskEngine.RiskTier.MODERATE_SOCIAL,
            oneShotRoute = "顶栏全局搜索直找同事/群/审批/文档/日程；底栏切消息/文档/工作台/通讯录。",
            adaptiveGuard = "对外发消息、打卡、审批提交前先确认对象与内容。",
            verifySignal = "消息/审批/文档定位准确。",
        ),
        MainstreamAppRsiSkill(
            id = "app_feishu", appNameZh = "飞书",
            packages = setOf("com.ss.android.lark"), aliases = listOf("飞书", "feishu", "lark"),
            riskTier = SolHumanAntiRiskEngine.RiskTier.MODERATE_SOCIAL,
            oneShotRoute = "顶栏全局搜索找人/群/云文档/日历会议；支持快速读摘要、建日程与起草回复。",
            adaptiveGuard = "发送群消息或提交审批前核对群名与内容。",
            verifySignal = "目标文档/会话/日程处理完成。",
        ),
        MainstreamAppRsiSkill(
            id = "app_wecom", appNameZh = "企业微信",
            packages = setOf("com.tencent.wework"), aliases = listOf("企业微信", "企微", "wecom"),
            riskTier = SolHumanAntiRiskEngine.RiskTier.MODERATE_SOCIAL,
            oneShotRoute = "顶栏放大镜直搜同事/客户群/邮件/工作台；底栏切消息/邮件/文档/工作台。",
            adaptiveGuard = "发客户消息或审批提交前严格核对接收方。",
            verifySignal = "准确进入目标会话或完成信息提取。",
        ),
        MainstreamAppRsiSkill(
            id = "app_xianyu", appNameZh = "闲鱼",
            packages = setOf("com.taobao.idlefish"), aliases = listOf("闲鱼", "xianyu"),
            riskTier = SolHumanAntiRiskEngine.RiskTier.STRICT_ANTI_BOT,
            oneShotRoute = "顶栏搜二手物品→按「最新发布/价格区间/信用极好/验货宝」筛选→核对成色描述与卖家信用。",
            adaptiveGuard = "高风控敏感，保持自然点击间隔；私聊议价与下单付款前停泊确认。",
            verifySignal = "筛选出高信用低价真实房源/商品并汇总。",
        ),
        MainstreamAppRsiSkill(
            id = "app_browser_webgame", appNameZh = "浏览器 / 网页与 H5 游戏",
            packages = setOf("com.android.chrome", "com.microsoft.emmx", "com.quark.browser", "com.UCMobile", "mark.via", "com.sec.android.app.sbrowser"),
            aliases = listOf("浏览器", "网页", "网页游戏", "h5", "chrome", "夸克", "edge"),
            riskTier = SolHumanAntiRiskEngine.RiskTier.LOW_UTILITY,
            oneShotRoute = "网页检索直接读正文/表格；网页 H5/Canvas 游戏自动切视觉网格坐标模式原地接管游玩。",
            adaptiveGuard = "网页游戏期间保护顶部地址栏(y<=78)防误退；遇到登录/下载 App 引导浮层优先点「继续浏览网页」。",
            verifySignal = "网页内容提取完整或 H5 游戏顺利通关/推进。",
        ),
    )

    /** Matches the active mainstream app RSI skill (by package name first, then intent alias). */
    fun matchAppSkill(intent: String, currentPkg: String = ""): MainstreamAppRsiSkill? {
        val pkgLow = currentPkg.trim().lowercase(Locale.ROOT)
        if (pkgLow.isNotEmpty()) {
            MAINSTREAM_APP_SKILLS.firstOrNull { sk -> sk.packages.any { it.equals(pkgLow, ignoreCase = true) } }?.let { return it }
        }
        val intentLow = intent.trim().lowercase(Locale.ROOT)
        if (intentLow.isEmpty()) return null
        return MAINSTREAM_APP_SKILLS.firstOrNull { sk ->
            sk.aliases.any { a -> intentLow.contains(a.lowercase(Locale.ROOT)) }
        }
    }

    /** Matches up to [topK] universal cross-app behavior RSI skills for ANY action (anti-overfitting!). */
    fun matchUniversalBehaviors(intent: String, topK: Int = 2): List<UniversalBehaviorSkill> {
        val clean = intent.trim()
        if (clean.isEmpty()) return emptyList()
        return UNIVERSAL_BEHAVIORS.filter { it.triggerRegex.containsMatchIn(clean) }.take(topK.coerceIn(1, 3))
    }

    /**
     * Formats a compact, minimal-step, adaptive, anti-overfitting RSI guidance block for Turn-0 & Takeover prompts,
     * optionally incorporating concise CRSI-SIM cross-model self-improvement hints within [maxChars].
     */
    fun formatAdaptiveRsiBlock(
        intent: String,
        currentPkg: String = "",
        maxChars: Int = 620,
        simGuidance: String = "",
    ): String {
        val appSkill = matchAppSkill(intent, currentPkg)
        val behaviors = matchUniversalBehaviors(intent, topK = 2)
        val cleanSim = simGuidance.trim()
        if (appSkill == null && behaviors.isEmpty() && cleanSim.isEmpty()) return ""
        val core = if (appSkill != null || behaviors.isNotEmpty()) {
            buildString {
                append("[⚡ RSI 泛化先验技能（最短路径 · 动态自适应 · 禁止过拟合）]\n")
                if (appSkill != null) {
                    append("• 应用直达（${appSkill.appNameZh} · 风控等级=${appSkill.riskTier.labelZh}）：${appSkill.oneShotRoute}\n")
                    append("  自适应防偏：${appSkill.adaptiveGuard} | 验收：${appSkill.verifySignal}\n")
                }
                behaviors.forEach { b ->
                    append("• 行为范式（${b.titleZh}）：${b.directGoalPlan} 遇改版/弹窗：${b.adaptiveFallback}\n")
                }
            }.trim()
        } else {
            ""
        }
        if (cleanSim.isEmpty()) return core.take(maxChars)
        if (core.isEmpty()) return cleanSim.take(maxChars)
        val simBudget = (maxChars / 3).coerceIn(100, 240)
        val trimmedSim = cleanSim.take(simBudget)
        val coreBudget = (maxChars - trimmedSim.length - 1).coerceAtLeast(120)
        return "${core.take(coreBudget)}\n$trimmedSim".trim().take(maxChars)
    }
}
