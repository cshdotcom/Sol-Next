/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.core.hyper

import java.net.URLEncoder

/**
 * **Sol Next v9.5.5 — Extended 260+ Mainstream App Expert Anatomy & 1-Step Deep-Link Registry**
 *
 * Complements [SolAppPlaybookAtlas] (200+ core apps) to deliver **460+ individually parsed
 * mainstream Chinese & global apps** across all 14 vertical categories with:
 *  - Exact Android package names & colloquial aliases,
 *  - Concise UI anatomy (tabs, search entry, filters, common popup traps, safety boundaries),
 *  - Zero-token progressive disclosure (ONLY the 1–2 matched apps are injected),
 *  - Deterministic 1-step Deep-Link URI teleportation (`resolveDirectDeepLink`) for 35+ flagship apps.
 */
private typealias ExtCat = SolAppPlaybookAtlas.Category
private typealias ExtPB = SolAppPlaybookAtlas.AppPlaybook

object SolExtendedAppAtlas {

    private fun app(
        id: String,
        name: String,
        cat: ExtCat,
        pkgs: List<String>,
        aliases: List<String>,
        guide: String,
    ) = ExtPB(id, name, cat, pkgs, aliases, guide)

    val EXTENDED_PLAYBOOKS: List<ExtPB> = listOf(
        // =========================================================================
        // 1. 社交、社区与海外通讯扩展 (20 Apps)
        // =========================================================================
        app("zhihu", "知乎", ExtCat.SOCIAL, listOf("com.zhihu.android"), listOf("知乎", "zhihu", "知乎热榜"),
            "顶栏「热榜」看实时议题，右上搜索框切「综合/回答/专栏/想法/盐选」；读高赞回答与评论区观点，避开盐选付费截断与推广卡；底栏「我的」查收藏夹与浏览历史。"),
        app("baidu_tieba", "百度贴吧", ExtCat.SOCIAL, listOf("com.baidu.tieba"), listOf("贴吧", "百度贴吧", "tieba"),
            "顶部搜吧名或帖子关键词；进吧切「最新回复/精华/看图」；点「只看楼主」快速读长帖；自动关闭开屏与游戏推广贴。"),
        app("hupu", "虎扑", ExtCat.SOCIAL, listOf("com.hupu.games"), listOf("虎扑", "hupu", "步行街", "虎扑评分"),
            "顶栏搜球队/赛事/步行街热帖/虎扑评分；底栏切「首页/赛事/社区/评分/我的」；赛事页直看实时比分与赛后打分。"),
        app("nga", "NGA玩家社区", ExtCat.SOCIAL, listOf("gov.pianzong.androidnga"), listOf("nga", "艾泽拉斯国家地理"),
            "底栏「社区」选游戏分区或顶栏搜攻略贴；进帖切「只看楼主/热评」；发帖回帖前需用户确认。"),
        app("coolapk", "酷安", ExtCat.SOCIAL, listOf("com.coolapk.market"), listOf("酷安", "coolapk", "酷安数码"),
            "顶栏搜机型/App/玩机教程，切「动态/应用/数码/话题」；查看真实机主评分与评论区避坑；下载安装前先核对安全。"),
        app("jike", "即刻", ExtCat.SOCIAL, listOf("com.ruguoapp.jike"), listOf("即刻", "jike"),
            "顶栏搜圈子与精选动态，底栏切「发现/动态/消息/我」；发动态或私信前需确认。"),
        app("maimai", "脉脉", ExtCat.SOCIAL, listOf("com.taou.maimai"), listOf("脉脉", "maimai", "职场社区"),
            "顶栏搜公司/岗位/薪资爆料/面经，切「职言/实名/职位」；投递或发私信前确认。"),
        app("facebook", "Facebook", ExtCat.SOCIAL, listOf("com.facebook.katana"), listOf("facebook", "脸书", "fb"),
            "右上放大镜搜人/主页/群组/Marketplace；底栏或顶栏切 Feed/Friends/Watch/Groups/Notifications；发帖评论前确认。"),
        app("messenger", "Messenger", ExtCat.SOCIAL, listOf("com.facebook.orca"), listOf("messenger", "fb消息"),
            "顶部搜索联系人与聊天记录，读未读消息；草拟回复发送前需确认。"),
        app("snapchat", "Snapchat", ExtCat.SOCIAL, listOf("com.snapchat.android"), listOf("snapchat", "snap"),
            "底栏切地图/聊天/相机/故事/Spotlight；发消息或 Snap 前由用户确认。"),
        app("threads", "Threads", ExtCat.SOCIAL, listOf("com.instagram.barcelona"), listOf("threads"),
            "底栏切首页/搜索/发帖/动态/主页；支持浏览热帖与回复，发布前确认。"),
        app("bluesky", "Bluesky", ExtCat.SOCIAL, listOf("xyz.blueskyweb.app"), listOf("bluesky", "bsky"),
            "底栏首页/搜索发现/通知/私信；支持按 Top/Latest 搜贴，发帖前确认。"),
        app("signal", "Signal", ExtCat.SOCIAL, listOf("org.thoughtcrime.securesms"), listOf("signal"),
            "右上放大镜搜联系人/消息；支持查未读摘要；发消息或通话前确认。"),
        app("viber", "Viber", ExtCat.SOCIAL, listOf("com.viber.voip"), listOf("viber"),
            "顶栏搜联系人/频道；发送消息或拨号前确认。"),
        app("wechat_work_ext", "微信读书社区/视频号", ExtCat.SOCIAL, listOf("com.tencent.weread"), listOf("微信读书想法", "微读"),
            "顶栏搜书名/作者，底栏切「发现/书架/故事/我」；看高赞想法与划线笔记，支持加入书架与听书。"),
        app("yy_voice", "YY/TT语音/KOOK", ExtCat.SOCIAL, listOf("com.duowan.mobile", "com.yiyou.ga", "cn.kaiheila"), listOf("yy语音", "tt语音", "kook", "开黑啦"),
            "顶栏搜频道/房间号；进语音房前确认麦克风静音状态；送礼充值严禁自动触发。"),
        app("xiaohongshu_lite", "小红书国际/点点", ExtCat.SOCIAL, listOf("com.xingin.diandian"), listOf("点点"),
            "顶部直接提问查本地吃喝玩乐与避坑攻略，整理真实用户评价与地图地址。"),
        app("pinterest", "Pinterest", ExtCat.SOCIAL, listOf("com.pinterest"), listOf("pinterest", "花瓣"),
            "底栏放大镜搜灵感图/穿搭/设计素材，点图保存至 Board 灵感板。"),
        app("quora", "Quora", ExtCat.SOCIAL, listOf("com.quora.android"), listOf("quora"),
            "右上放大镜搜英文问答与专业见解，展开高赞长回答汇总。"),
        app("tumblr", "Tumblr", ExtCat.SOCIAL, listOf("com.tumblr"), listOf("tumblr", "汤不热"),
            "底栏放大镜按标签搜图文动态，支持收藏与关注博客。"),

        // =========================================================================
        // 2. 长短视频、短剧与直播扩展 (22 Apps)
        // =========================================================================
        app("douyin_huoshan", "抖音火山版", ExtCat.VIDEO, listOf("com.ss.android.ugc.live"), listOf("抖音火山版", "火山小视频"),
            "右上放大镜搜视频/主播；右侧点赞评论收藏；自动关闭金币提现与签到弹窗。"),
        app("hongguo_drama", "红果免费短剧", ExtCat.VIDEO, listOf("com.phoenix.read"), listOf("红果短剧", "红果免费短剧"),
            "顶栏搜短剧名/题材，底栏切「剧场/找剧/福利/追剧」；播页点「选集」切集数与倍速，自动跳过金币广告弹窗。"),
        app("hema_drama", "河马剧场", ExtCat.VIDEO, listOf("com.dianzhong.hema"), listOf("河马剧场"),
            "顶栏搜热门短剧，播页选集/调倍速/加入追剧；解锁付费集前由用户确认。"),
        app("sohu_video", "搜狐视频", ExtCat.VIDEO, listOf("com.sohu.sohuvideo"), listOf("搜狐视频"),
            "顶栏搜美剧/自制剧/知识直播，播页切清晰度与选集，「我的」查观看历史。"),
        app("migu_video", "咪咕视频", ExtCat.VIDEO, listOf("com.cmcc.cmvideo"), listOf("咪咕视频", "咪咕体育"),
            "底栏「体育」直看英超/NBA/CBA/中超直播与赛程回放；顶栏搜赛事球队；切解说声道与高清画质，开通会员前确认。"),
        app("yangshipin", "央视频", ExtCat.VIDEO, listOf("com.cctv.yangshipin.app.androidp"), listOf("央视频", "cctv", "央视直播"),
            "底栏「电视」直切 CCTV1-17 与各省卫视直播及 7 天回看；顶栏搜新闻/春晚/纪录片。"),
        app("hanxiaoquan", "韩小圈", ExtCat.VIDEO, listOf("com.hanju.tv", "com.kankan.hanju"), listOf("韩小圈", "韩剧tv"),
            "顶栏搜韩剧/韩综，选集播放与清晰度切换，自动关闭插屏广告。"),
        app("cc_live", "网易CC直播", ExtCat.VIDEO, listOf("com.netease.cc"), listOf("cc直播", "网易cc"),
            "顶栏搜梦幻西游/永劫无间/蛋仔主播与赛事；严禁自动刷礼物充值。"),
        app("yingke_huajiao", "映客/花椒直播", ExtCat.VIDEO, listOf("com.meelive.ingkee", "com.huajiao"), listOf("映客", "花椒直播"),
            "顶栏搜房间号或主播名；仅观播与文字互动，严禁触碰打赏送礼。"),
        app("disney_plus", "Disney+", ExtCat.VIDEO, listOf("com.disney.disneyplus"), listOf("disney+", "迪士尼+"),
            "底栏放大镜搜漫威/皮克斯/星战/剧集；支持 Watchlist、音轨字幕切换与选集。"),
        app("prime_video", "Prime Video", ExtCat.VIDEO, listOf("com.amazon.avod.thirdpartyclient"), listOf("prime video", "亚马逊视频"),
            "底栏 Find 搜片名，注意区分 Included with Prime 与付费租买，租购前由用户确认。"),
        app("twitch", "Twitch", ExtCat.VIDEO, listOf("tv.twitch.android.app"), listOf("twitch", "图奇"),
            "底栏 Browse/Search 搜游戏分区或主播；播页切画质与聊天室；订阅送 Bits 前确认。"),
        app("bilibili_intl", "Bilibili 国际版", ExtCat.VIDEO, listOf("com.bstar.intl"), listOf("b站国际版", "bilibili global"),
            "顶栏搜番剧/UP主，支持多语字幕切换与选集播放。"),
        app("hulu_max", "Max / Hulu", ExtCat.VIDEO, listOf("com.wbd.stream", "com.hulu.plus"), listOf("hbo max", "max视频", "hulu"),
            "底栏 Search 搜剧集电影，选季选集与字幕音轨，续订前确认。"),
        app("plex_emby", "Plex / Emby / Jellyfin", ExtCat.VIDEO, listOf("com.plexapp.android", "com.mb.android", "org.jellyfin.mobile"), listOf("plex", "emby", "jellyfin", "影音库"),
            "顶栏放大镜搜本地/NAS 影视库片名，选音轨字幕与继续播放。"),
        app("mx_vlc_player", "VLC / MX Player / Nova Video", ExtCat.VIDEO, listOf("org.videolan.vlc", "com.mxtech.videoplayer.ad", "org.courville.nova"), listOf("vlc", "mx player", "本地播放器"),
            "按文件夹/视频列表找本地视频播放，支持倍速、软硬解、加载外挂字幕与音轨切换。"),
        app("acfun", "AcFun (A站)", ExtCat.VIDEO, listOf("tv.acfun.core"), listOf("acfun", "a站"),
            "顶栏搜视频/UP主/文章区，支持弹幕开关、选集与评论区浏览。"),
        app("kuaikan_short", "星芽免费短剧/点众短剧", ExtCat.VIDEO, listOf("com.xingya.drama", "com.dz.shortdrama"), listOf("星芽短剧", "免费短剧"),
            "顶栏搜短剧，播页选集与倍速播放，自动关看广告领币弹窗。"),
        app("youtube_kids", "YouTube Kids", ExtCat.VIDEO, listOf("com.google.android.apps.youtube.kids"), listOf("youtube kids"),
            "顶栏按卡通/儿歌/学习分类或搜索，家长设置需验证。"),
        app("vimeo", "Vimeo", ExtCat.VIDEO, listOf("com.vimeo.android.videoapp"), listOf("vimeo"),
            "底栏搜索高清独立短片与设计作品，支持 Watch Later 收藏。"),
        app("apple_tv_android", "Apple TV", ExtCat.VIDEO, listOf("com.apple.atve.android.appletv"), listOf("apple tv"),
            "底栏 Search 搜原创新剧与电影，支持加入 Up Next，购片前确认。"),
        app("douyin_studio", "抖音精选/抖音商城", ExtCat.VIDEO, listOf("com.ss.android.ugc.aweme.jx", "com.ss.android.ugc.livelite"), listOf("抖音精选", "抖音商城版"),
            "抖音精选专注中长优质视频与合集搜索；抖音商城版直搜比价查订单，付款前由用户确认。"),

        // =========================================================================
        // 3. 电商、生鲜、二手、潮玩与海淘扩展 (32 Apps)
        // =========================================================================
        app("tmall_app", "天猫", ExtCat.ECOMMERCE, listOf("com.tmall.wireless"), listOf("天猫app", "天猫超市"),
            "顶栏搜品牌旗舰店与天猫超市日百，按销量/好评/自营筛选；核对满减券后价；付款前确认。"),
        app("vipshop", "唯品会", ExtCat.ECOMMERCE, listOf("com.achievo.vipshop"), listOf("唯品会", "vipshop"),
            "顶栏搜品牌服饰美妆，按折扣/尺码/自营筛选，核对正品特卖价与退换政策；下单前确认。"),
        app("dewu", "得物", ExtCat.ECOMMERCE, listOf("com.shizhuang.duapp"), listOf("得物", "毒app", "dewu"),
            "底栏「购买」顶栏搜球鞋/潮牌/数码，进详情选尺码看极速发货/闪电直发/普通发货实价与鉴别记录；下单前确认。"),
        app("xianyu", "闲鱼", ExtCat.ECOMMERCE, listOf("com.taobao.idlefish"), listOf("闲鱼", "咸鱼", "二手交易"),
            "顶栏直搜二手好物，点「筛选」勾「个人卖家/芝麻信用极好/最新/包邮/价格区间」避开专业商贩；底栏「消息」聊卖家，「我的」查卖出/买到；拍下付款与发消息前确认。"),
        app("zhuanzhuan", "转转", ExtCat.ECOMMERCE, listOf("com.wuba.zhuanzhuan"), listOf("转转", "官方验机"),
            "顶栏搜二手手机/数码，优先看「官方验」成色报告（99新/95新、电池健康、质保）；下单或回收估价确认。"),
        app("aihuishou", "爱回收", ExtCat.ECOMMERCE, listOf("com.aihuishou.app"), listOf("爱回收", "拍拍回收"),
            "顶栏搜机型填成色参数查回收估价，预约上门或门店回收前由用户确认。"),
        app("suning", "苏宁易购", ExtCat.ECOMMERCE, listOf("com.suning.mobile.ebuy"), listOf("苏宁", "苏宁易购"),
            "顶栏搜家电数码，勾「自营/以旧换新/国补」核对安装政策与券后价；付款前确认。"),
        app("dangdang", "当当", ExtCat.ECOMMERCE, listOf("com.dangdang.buy2"), listOf("当当", "当当网"),
            "顶栏搜书名/ISBN/出版社，勾「自营」对比满减券后实价；下单前确认。"),
        app("xiaomi_mall", "小米商城", ExtCat.ECOMMERCE, listOf("com.xiaomi.shop"), listOf("小米商城", "mi store"),
            "顶栏搜小米手机/家电/配件，看颜色内存配置、国补优惠与发货时间；「我的」查订单与售后；付款前确认。"),
        app("huawei_vmall", "华为商城 (VMALL)", ExtCat.ECOMMERCE, listOf("com.vmall.client"), listOf("华为商城", "vmall"),
            "顶栏搜华为手机/平板/穿戴/智选，看版本库存与预约时间；下单付款前确认。"),
        app("oppo_vivo_honor_store", "OPPO/vivo/荣耀商城", ExtCat.ECOMMERCE, listOf("com.heytap.market", "com.oppo.store", "com.vivo.space", "com.hihonor.vmall"), listOf("oppo商城", "vivo商城", "荣耀商城"),
            "顶栏搜官方机型与配件，核对版本与以旧换新补贴；付款前确认。"),
        app("apple_store_app", "Apple Store", ExtCat.ECOMMERCE, listOf("com.apple.android.store"), listOf("apple store", "苹果官方商城"),
            "底栏 Search 搜 iPhone/Mac/iPad/配件，查看直营店现货与分期方案；下单前确认。"),
        app("dingdong_fresh", "叮咚买菜", ExtCat.ECOMMERCE, listOf("com.yaya.zone"), listOf("叮咚买菜", "叮咚"),
            "先核对顶部收货地址，顶栏搜生鲜蔬果肉蛋，查看起送价/配送费/预计送达与领券；结账前确认。"),
        app("xiaoxiang_supermarket", "小象超市 (美团买菜)", ExtCat.ECOMMERCE, listOf("com.meituan.retail.v.android"), listOf("小象超市", "美团买菜"),
            "核对顶部地址，顶栏搜生鲜日百，勾优惠券对比满减；「我的」查订单配送进度；付款前确认。"),
        app("pupu_supermarket", "朴朴超市", ExtCat.ECOMMERCE, listOf("com.pupumall.customer"), listOf("朴朴", "朴朴超市"),
            "核对顶部配送地址，顶栏搜商品加购，确认配送费与满减券；结算付款前确认。"),
        app("sams_club", "山姆会员商店", ExtCat.ECOMMERCE, listOf("cn.samsclub.app"), listOf("山姆", "山姆会员店", "sam's club"),
            "核对顶部「极速达/全城配」地址，顶栏搜爆品（瑞士卷/烤鸡/牛肉卷），看库存与限购；下单付款前确认。"),
        app("seven_fresh", "七鲜 / 永辉生活 / 多点", ExtCat.ECOMMERCE, listOf("com.jd.jdlite.fresh", "cn.yonghui.hyd", "com.wm.dmall"), listOf("七鲜", "永辉生活", "多点", "dmall", "大润发优鲜"),
            "核对门店/地址，顶栏搜生鲜日百并领取门店满减券；付款前由用户确认。"),
        app("netease_yanxuan", "网易严选 / 小米有品", ExtCat.ECOMMERCE, listOf("com.netease.yanxuan", "com.xiaomi.youpin"), listOf("网易严选", "小米有品"),
            "顶栏搜家居/数码/食品，看评分与 Pro 会员价；「个人」查订单与物流；付款前确认。"),
        app("smzdm", "什么值得买", ExtCat.ECOMMERCE, listOf("com.smzdm.client.android"), listOf("什么值得买", "值得买", "张大妈"),
            "顶栏搜商品名切「好价/社区」，按「最新/最值」筛选历史低价、凑单攻略与值率评论，帮用户比价避坑。"),
        app("alibaba_1688", "1688", ExtCat.ECOMMERCE, listOf("com.alibaba.wireless"), listOf("1688", "阿里巴巴批发"),
            "顶栏搜源头工厂货源或拍图找同款，勾「支持一件代发/实力商家/48h发货」核对起批量与运费；下单前确认。"),
        app("shihuo", "识货", ExtCat.ECOMMERCE, listOf("com.hupu.shihuo"), listOf("识货"),
            "顶栏搜球鞋/数码/运动装备，横向对比淘宝/京东/得物全网实时底价。"),
        app("jd_daojia", "京东到家 / 京东秒送", ExtCat.ECOMMERCE, listOf("com.jingdong.pdj"), listOf("京东到家", "京东秒送"),
            "核对顶部地址，搜商超/药店/数码即时达，对比满减与运费；下单前确认。"),
        app("temu", "Temu", ExtCat.ECOMMERCE, listOf("com.einnovation.temu"), listOf("temu"),
            "顶栏搜商品按销量/评分/价格筛选，自动关转盘大促弹窗；结算前由用户确认。"),
        app("shein", "SHEIN", ExtCat.ECOMMERCE, listOf("com.zzkko"), listOf("shein", "希音"),
            "顶栏搜服饰，看尺码表与实拍评价，支持加购与领券；结账前确认。"),
        app("aliexpress", "AliExpress (速卖通)", ExtCat.ECOMMERCE, listOf("com.alibaba.aliexpresshd"), listOf("aliexpress", "速卖通"),
            "顶栏搜商品勾 Choice / Free Shipping，核对配送时效与税费；付款前确认。"),
        app("shopee", "Shopee", ExtCat.ECOMMERCE, listOf("com.shopee.id", "com.shopee.sg", "com.shopee.th", "com.shopee.tw", "com.shopee.my"), listOf("shopee", "虾皮"),
            "顶栏搜商品勾 Mall / Free Shipping，领平台券对比实付；结账前确认。"),
        app("bestbuy_costco", "Best Buy / Costco", ExtCat.ECOMMERCE, listOf("com.bestbuy.android", "com.costco.app.android"), listOf("best buy", "costco"),
            "顶栏搜电子产品/日百，查门店自提库存与会员价；下单前确认。"),
        app("duodian_benlai", "本来生活 / 顺丰优选", ExtCat.ECOMMERCE, listOf("com.benlai.android"), listOf("本来生活"),
            "顶栏搜水果生鲜礼盒，核对配送日期与礼券；付款前确认。"),
        app("kuaishou_shop", "快手小店 / 抖店", ExtCat.ECOMMERCE, listOf("com.kuaishou.merchant", "com.fxg.merchant"), listOf("快手小店", "抖店"),
            "商家端看实时成交、待发货订单与售后工单；修改价格、退款与发货前需用户确认。"),
        app("poizon_stockx", "StockX / GOAT", ExtCat.ECOMMERCE, listOf("com.stockx.stockx", "com.airgoat.goat"), listOf("stockx", "goat"),
            "顶栏搜球鞋潮玩查实时挂单价与历史成交曲线；出价购买前由用户确认。"),
        app("ikea_app", "宜家家居 (IKEA)", ExtCat.ECOMMERCE, listOf("com.ingka.ikea.app", "cn.ikea.android"), listOf("宜家", "ikea"),
            "顶栏搜家具名称或货号，查附近商场现货货架位与配送费；下单前确认。"),
        app("muji_uniqlo", "优衣库 / 无印良品 (MUJI)", ExtCat.ECOMMERCE, listOf("com.uniqlo.cn", "com.muji.passport"), listOf("优衣库", "uniqlo", "无印良品", "muji"),
            "顶栏搜商品货号或品类，查门店尺码库存、限时特优与会员券；付款前确认。"),

        // =========================================================================
        // 4. 外卖、本地生活与连锁餐饮茶饮 (26 Apps)
        // =========================================================================
        app("kfc_cn", "肯德基 (KFC)", ExtCat.LOCAL_LIFE, listOf("com.yek.android.kfc.activitys"), listOf("肯德基", "kfc", "疯狂星期四"),
            "首页选「自助点餐(到店)」或「宅急送(外卖)」，先核对门店/地址；点「卡包/大神卡/V金」核对优惠券，选餐加购后停在支付前由用户确认。"),
        app("mcdonalds_cn", "麦当劳", ExtCat.LOCAL_LIFE, listOf("com.mcdonalds.gma.cn"), listOf("麦当劳", "金拱门", "麦麦", "mcdonalds"),
            "首页切「到店取餐」或「麦乐送」，先查「我的优惠券/随心配1+1/麦金卡」，加购确认取餐门店后停在支付前确认。"),
        app("starbucks_cn", "星巴克", ExtCat.LOCAL_LIFE, listOf("com.starbucks.cn"), listOf("星巴克", "星爸爸", "starbucks"),
            "首页选「啡快(到店自取)」或「专星送」，核对门店、杯型/冷热/糖度/奶基底定制项与星享俱乐部好礼券；支付前确认。"),
        app("luckin_coffee", "瑞幸咖啡", ExtCat.LOCAL_LIFE, listOf("com.lucky.luckyclient"), listOf("瑞幸", "瑞幸咖啡", "luckin"),
            "底栏「点餐」核对门店/自提外送，选「9.9元/每周券」与饮品冷热/糖度；「我的→咖啡钱包/优惠券」查余券；支付前确认。"),
        app("cotti_coffee", "库迪咖啡", ExtCat.LOCAL_LIFE, listOf("com.cotti.coffee"), listOf("库迪", "库迪咖啡"),
            "首页核对门店选「到店取/外卖」，勾选满减或 9.9 元券，定制冰度甜度；付款前确认。"),
        app("chagee", "霸王茶姬", ExtCat.LOCAL_LIFE, listOf("com.chagee.app"), listOf("霸王茶姬", "伯牙绝弦"),
            "选门店后挑饮品定制冰度与甜度，查会员券；停在支付前由用户确认。"),
        app("heytea", "喜茶 (HEYTEA GO)", ExtCat.LOCAL_LIFE, listOf("com.heytea.android"), listOf("喜茶", "heytea"),
            "首页切「门店自取/喜外送」，核对排队杯数与门店，选冰度/甜度/小料；支付前确认。"),
        app("naixue", "奈雪的茶", ExtCat.LOCAL_LIFE, listOf("com.naixue.app"), listOf("奈雪", "奈雪的茶"),
            "核对门店选茶饮与软欧包，核对会员券与免配门槛；付款前确认。"),
        app("mixue", "蜜雪冰城", ExtCat.LOCAL_LIFE, listOf("com.mxbc.mxsa"), listOf("蜜雪冰城", "雪王"),
            "核对门店与自取/外送，选饮品冰度甜度与优惠券；支付前确认。"),
        app("haidilao", "海底捞", ExtCat.LOCAL_LIFE, listOf("com.haidilao"), listOf("海底捞"),
            "首页选「排号/订座」，挑附近门店、人数与就餐时段，支持查排队桌数与菜品；提交订座/核销前确认。"),
        app("pizzahut_cn", "必胜客", ExtCat.LOCAL_LIFE, listOf("com.yumc.pizzahut"), listOf("必胜客", "pizzahut"),
            "选堂食/自取/外送，查周三半价与优惠券，选披萨饼底尺寸；付款前确认。"),
        app("burgerking_dominos", "汉堡王 / 达美乐 / 塔斯汀", ExtCat.LOCAL_LIFE, listOf("com.burgerking.cn", "com.dominos.cn"), listOf("汉堡王", "达美乐", "塔斯汀", "华莱士", "老乡鸡"),
            "先核对门店/外送地址，查首页神券与套餐再加购；提交付款前严格由用户确认。"),
        app("chabaidao_guming", "茶百道 / 古茗 / 沪上阿姨 / 一点点", ExtCat.LOCAL_LIFE, listOf("com.chabaidao.app", "com.guming.app"), listOf("茶百道", "古茗", "沪上阿姨", "一点点"),
            "核对门店与自取/外送，选甜度/冰度/小料，领会员券后停在支付前确认。"),
        app("meituan_youxuan", "美团优选 / 多多买菜", ExtCat.LOCAL_LIFE, listOf("com.meituan.qcs.r.android"), listOf("美团优选", "多多买菜"),
            "核对自提团长门店，搜日百生鲜对比次日达价格；支付前由用户确认。"),
        app("koubei", "口碑", ExtCat.LOCAL_LIFE, listOf("com.taobao.mobile.dipei"), listOf("口碑"),
            "顶栏搜美食/休闲团购套餐，按好评与距离筛选；买单前确认。"),
        app("dianping_ext", "大众点评找店排号", ExtCat.LOCAL_LIFE, listOf("com.dianping.v1"), listOf("大众点评", "点评", "必吃榜", "黑珍珠"),
            "顶栏搜菜系/商圈/必吃榜，按「好评优先/距离优先/人均」筛选，读最近真实差评与必点菜，支持在线取号/订座（提交前确认）。"),
        app("grubhub_foodpanda", "Grubhub / Foodpanda / Wolt", ExtCat.LOCAL_LIFE, listOf("com.grubhub.android", "com.global.foodpanda.android", "com.wolt.android"), listOf("grubhub", "foodpanda", "wolt"),
            "Verify delivery address first, search restaurants, compare ETA & fees, stop before placing order."),
        app("opentable_resy", "OpenTable / Resy", ExtCat.LOCAL_LIFE, listOf("com.opentable", "com.resy.android"), listOf("opentable", "resy"),
            "Search restaurant + party size + date/time, verify cancellation policy, confirm with user before booking."),
        app("meituan_waimai_app", "美团外卖独立版", ExtCat.LOCAL_LIFE, listOf("com.sankuai.meituan.takeoutnew"), listOf("美团外卖"),
            "先核对顶部地址并领「神券/膨胀券」，搜索对比起送价/配送费/实付/月售/好评；下单付款前严格确认。"),
        app("eleme_app", "饿了么", ExtCat.LOCAL_LIFE, listOf("me.ele"), listOf("饿了么", "饿了吗", "eleme"),
            "先核对顶部地址并领「吃货卡/天天爆红包」，搜商家按好评/距离/实付筛选；「我的」查订单与配送进度；付款前确认。"),
        app("sam_costco_delivery", "沃尔玛 / 家乐福 / 麦德龙", ExtCat.LOCAL_LIFE, listOf("com.walmart.cn", "com.metro.cn"), listOf("沃尔玛", "麦德龙"),
            "核对门店与极速达地址，搜生鲜日百并核对优惠券；结账前由用户确认。"),
        app("cinema_maoyan", "猫眼", ExtCat.LOCAL_LIFE, listOf("com.sankuai.movie"), listOf("猫眼", "猫眼电影", "猫眼演出"),
            "顶栏搜影片/影院/演唱会，查评分/排片场次/IMAX/杜比厅与票价；选座锁票与付款前必须确认。"),
        app("cinema_taopiaopiao", "淘票票", ExtCat.LOCAL_LIFE, listOf("com.taobao.movie.android"), listOf("淘票票"),
            "顶栏搜电影与附近影院，对比场次票价与观影券；选座购票前由用户确认。"),
        app("damai_ticket", "大麦 / 摩天轮票务", ExtCat.LOCAL_LIFE, listOf("cn.damai", "com.moretickets.app"), listOf("大麦", "大麦网", "摩天轮", "演唱会抢票"),
            "顶栏搜演出/城市/场次，查看开票时间、实名制观演人与退票规则；抢票锁单付款前严格确认。"),
        app("ktv_bar_life", "美团休闲玩乐 / 享库存", ExtCat.LOCAL_LIFE, listOf("com.sankuai.meituan"), listOf("美团团购", "美团酒店", "美团买药"),
            "首页直入美食/酒店/买药/休闲娱乐频道，按销量好评与距离比价核对退改规则；下单付款前确认。"),
        app("guoshu_fresh", "百果园 / 鲜丰水果", ExtCat.LOCAL_LIFE, listOf("com.pagoda.buy"), listOf("百果园", "鲜丰水果"),
            "核对门店地址，选果品规格与果切备注；付款前确认。"),

        // =========================================================================
        // 5. 出行、航司、酒店与新能源充电 (34 Apps)
        // =========================================================================
        app("tencent_map", "腾讯地图", ExtCat.TRAVEL, listOf("com.tencent.map"), listOf("腾讯地图"),
            "顶栏搜目的地，选「路线」对比驾车/公交/地铁/步行耗时与红绿灯，支持直接开启导航或打车比价（叫车前确认）。"),
        app("huaxiaozhu", "花小猪打车", ExtCat.TRAVEL, listOf("com.xiaojukeji.didi.passenger.huaxiaozhu"), listOf("花小猪", "花小猪打车"),
            "核对上下车定位与一口价估算，叫车发单前必须由用户确认。"),
        app("t3_caocao_xiangdao", "T3出行 / 曹操出行 / 享道出行 / 如祺出行", ExtCat.TRAVEL, listOf("com.t3go.passenger", "cn.caocaokeji.user", "com.saicmobility.passenger", "com.ruqi.travel"), listOf("t3出行", "曹操出行", "享道出行", "如祺出行"),
            "核对起终点定位，对比预估价与车型；点击呼叫发单前严格确认。"),
        app("dida_hello", "嘀嗒出行 / 哈啰", ExtCat.TRAVEL, listOf("com.didapinche.booking", "com.jingyao.easybike"), listOf("嘀嗒出行", "哈啰", "哈啰单车", "哈啰顺风车"),
            "切「单车/顺风车/打车」，扫码骑行可直接开扫码页；发布顺风车行程或付款前确认。"),
        app("mafengwo_qyer", "马蜂窝 / 穷游", ExtCat.TRAVEL, listOf("com.mfw.roadbook", "com.qyer.android.jinnang"), listOf("马蜂窝", "穷游", "旅游攻略"),
            "顶栏搜目的地攻略、自由行路线、避坑与景点门票评测，整理每日行程清单。"),
        app("umetrip_variflight", "航旅纵横 / 飞常准", ExtCat.TRAVEL, listOf("com.umetrip.android.msky.app", "com.feeyo.vz.pro.domestic"), listOf("航旅纵横", "飞常准", "航班动态", "值机"),
            "顶栏输航班号或航线查准点率、值机柜台、登机口、行李转盘与延误预警；在线值机选座提交前确认。"),
        app("air_china", "中国国航", ExtCat.TRAVEL, listOf("com.rytong.airchina"), listOf("国航", "中国国航"),
            "首页查航班机票、凤凰知音里程、航班动态与值机；锁票付款前确认。"),
        app("china_southern", "南方航空", ExtCat.TRAVEL, listOf("com.csair.mbp"), listOf("南航", "南方航空"),
            "首页查机票、明珠里程、退改与在线值机；购票付款前确认。"),
        app("china_eastern", "东方航空", ExtCat.TRAVEL, listOf("com.rytong.ceair"), listOf("东航", "东方航空"),
            "首页查机票、东方万里行积分、值机与航班动态；付款前确认。"),
        app("hainan_spring_xiamen_air", "海南航空 / 春秋航空 / 厦门航空 / 深圳航空", ExtCat.TRAVEL, listOf("com.hnair.app", "com.ch.app", "com.xiamenair.app", "com.szair.app"), listOf("海航", "海南航空", "春秋航空", "厦航", "厦门航空", "深航", "深圳航空"),
            "查航线机票与行李额规定（春秋注意免费手提行李限重），查值机与动态；付款前确认。"),
        app("huazhu", "华住会", ExtCat.TRAVEL, listOf("com.htinns"), listOf("华住会", "汉庭", "全季", "桔子酒店"),
            "核对城市/入住离店日期，筛选全季/汉庭/桔子等品牌，看会员价、早餐与免费取消政策；预订付款前确认。"),
        app("jinjiang_atour", "锦江荟 / 亚朵", ExtCat.TRAVEL, listOf("com.plateno.botaoota", "com.atour.life"), listOf("锦江荟", "亚朵", "亚朵酒店", "维也纳酒店"),
            "选城市日期搜酒店，核对会员折扣、含早与退改条款；下单前确认。"),
        app("marriott_hilton_ihg", "万豪旅享家 / 希尔顿 / 洲际 IHG", ExtCat.TRAVEL, listOf("com.marriott.mrt", "com.hilton.android.hhonors", "com.ihg.apps.android"), listOf("万豪", "marriott", "希尔顿", "hilton", "ihg", "洲际"),
            "Search city & dates, compare member/points rates & cancellation deadline; confirm before booking."),
        app("teld_starcharge", "特来电 / 星星充电 / e充电 / 小桔充电 / 快电", ExtCat.TRAVEL, listOf("com.teld.app", "com.wanbang.starcharge", "com.sgcc.echarge", "com.didichuxing.amap", "com.czb.kuaidian"), listOf("特来电", "星星充电", "国家电网e充电", "e充电", "小桔充电", "快电", "找充电桩"),
            "定位查附近快充桩空闲枪数、分时电价、服务费与停车减免政策；扫码启充与支付前由用户确认。"),
        app("subway_bus_china", "车来了 / 亿通行 / Metro大都会 / 羊城通", ExtCat.TRAVEL, listOf("com.ygkj.chelaile.standard", "com.ruubypay.yitongxing", "com.shmetro.app"), listOf("车来了", "实时公交", "亿通行", "大都会", "地铁乘车码"),
            "车来了顶栏搜公交线路查实时到站分钟数与拥挤度；地铁类打开乘车码或查首末班车与换乘。"),
        app("tongcheng_qunar", "同程旅行 / 去哪儿旅行", ExtCat.TRAVEL, listOf("com.tongcheng.android", "com.Qunar"), listOf("同程", "同程旅行", "去哪儿", "去哪儿网"),
            "首页切机票/火车票/酒店/门票，对比含税总价与退改签，关闭附加保险/加速包勾选；付款前确认。"),
        app("fliggy", "飞猪旅行", ExtCat.TRAVEL, listOf("com.taobao.trip"), listOf("飞猪", "飞猪旅行"),
            "首页搜机票/酒店/景区门票/签证，查信用住与退改政策；下单付款前确认。"),
        app("ctrip_ext", "携程旅行", ExtCat.TRAVEL, listOf("ctrip.android.view"), listOf("携程", "携程旅行", "ctrip"),
            "首页切机票/酒店/火车票/旅游，取消不必要的保险与加速包，核对含税价与退改政策；支付前严格确认。"),
        app("rail_12306_ext", "铁路12306", ExtCat.TRAVEL, listOf("com.MobileTicket"), listOf("12306", "铁路12306", "火车票", "高铁票"),
            "输入出发站/到达站与乘车日期，勾「只看高铁/动车」，查二等座/一等座余票与候补状态；选乘车人提交订单及支付前严格确认。"),
        app("zuche_ehi", "神州租车 / 一嗨租车", ExtCat.TRAVEL, listOf("com.szzc", "com.ehi.car"), listOf("神州租车", "一嗨租车"),
            "核对取还车网点与时间，对比车型日租、保险保障与押金条款；下单前确认。"),
        app("google_flights_maps", "Google Maps / Apple Maps / Citymapper", ExtCat.TRAVEL, listOf("com.google.android.apps.maps", "com.citymapper.app.release"), listOf("google maps", "谷歌地图", "citymapper"),
            "Search place, compare driving/transit/walking ETA, reviews & opening hours; start navigation directly or confirm ride booking."),

        // =========================================================================
        // 6. 办公、AI、网盘、笔记、邮件与开发工具扩展 (36 Apps)
        // =========================================================================
        app("tencent_meeting", "腾讯会议", ExtCat.WORK, listOf("com.tencent.wemeet.app"), listOf("腾讯会议", "wemeet"),
            "首页点「加入会议」输入会议号，默认先确认麦克风与摄像头开关状态；支持查「预定会议」列表与历史录屏纪要。"),
        app("zoom_teams", "Zoom / Microsoft Teams", ExtCat.WORK, listOf("us.zoom.videomeetings", "com.microsoft.teams"), listOf("zoom", "teams", "微软teams"),
            "Join meeting by ID/link (verify mic/cam mute before joining), check chats & calendar; confirm before sending external messages."),
        app("shimo_tencent_docs", "石墨文档 / 腾讯文档 / 金山文档", ExtCat.WORK, listOf("chuxin.shimo.shimowendang", "com.tencent.docs", "cn.wps.kdocs"), listOf("石墨文档", "腾讯文档", "金山文档"),
            "顶栏搜文档名，支持阅读全文、新建文档/表格与导出；修改共享权限或删除文档前确认。"),
        app("yuque", "语雀", ExtCat.WORK, listOf("com.yuque.mobile.android.app"), listOf("语雀", "yuque"),
            "顶栏搜知识库/文档，支持新建小记与整理大纲；公开分享或删除前确认。"),
        app("obsidian_flomo_mubu", "Obsidian / flomo / 幕布 / XMind", ExtCat.WORK, listOf("md.obsidian", "com.flomoapp.flomo", "com.mubu.app", "net.xmind.doughnut"), listOf("obsidian", "flomo", "浮墨", "幕布", "xmind", "思维导图"),
            "顶栏搜索笔记/标签，支持新建笔记/思维导图节点与查看双链；删除库文件前确认。"),
        app("evernote_youdao", "印象笔记 / 有道云笔记", ExtCat.WORK, listOf("com.yinxiang", "com.youdao.note"), listOf("印象笔记", "有道云笔记", "evernote"),
            "顶栏搜笔记关键词，支持阅读、整理标签与新建笔记；删除或清空回收站前确认。"),
        app("aliyundrive", "阿里云盘", ExtCat.WORK, listOf("com.alicloud.databox"), listOf("阿里云盘", "阿里网盘"),
            "顶栏搜文件名，底栏切「文件/相册/放映室/资源库」；支持预览、转存与下载，删除或分享外链前确认。"),
        app("quark_pan_xunlei", "夸克网盘 / 迅雷 / 115 / 天翼云盘 / 移动云盘 / PikPak", ExtCat.WORK, listOf("com.quark.browser", "com.xunlei.downloadprovider", "com.ylmf.androidclient", "com.cn21.ecloud", "com.chinamobile.mcloud", "com.pikcloud.pikpak"), listOf("夸克网盘", "迅雷", "115网盘", "天翼云盘", "移动云盘", "pikpak"),
            "切网盘 Tab 顶栏搜文件，支持在线预览、转存与下载；开通会员或删除文件前确认。"),
        app("onedrive_gdrive_dropbox", "Google Drive / OneDrive / Dropbox", ExtCat.WORK, listOf("com.google.android.apps.docs", "com.microsoft.skydrive", "com.dropbox.android"), listOf("google drive", "谷歌云盘", "onedrive", "dropbox"),
            "Search files by name/type, read docs or download; confirm before changing sharing permissions or deleting."),
        app("qq_mail_netease_mail", "QQ邮箱 / 网易邮箱大师 / 阿里邮箱 / 139邮箱", ExtCat.WORK, listOf("com.tencent.androidqqmail", "com.netease.mail", "com.alibaba.cloudmail", "cn.cj.pe"), listOf("qq邮箱", "网易邮箱", "邮箱大师", "阿里邮箱", "139邮箱"),
            "顶栏搜发件人/主题/附件，查未读邮件与验证码；草拟回复邮件后停在「发送」前由用户确认。"),
        app("outlook_spark", "Outlook / Spark / Proton Mail", ExtCat.WORK, listOf("com.microsoft.office.outlook", "com.readdle.spark", "ch.protonmail.android"), listOf("outlook", "spark邮箱", "protonmail"),
            "Search inbox/calendar, summarize unread threads, draft replies and confirm before sending."),
        app("chatgpt_claude_gemini", "ChatGPT / Claude / Gemini / Perplexity / Poe", ExtCat.AI_BROWSER, listOf("com.openai.chatgpt", "com.anthropic.claude", "com.google.android.apps.bard", "ai.perplexity.app.android", "com.poe.android"), listOf("chatgpt", "claude", "gemini", "perplexity", "poe"),
            "左上角切历史会话或新对话，顶部选模型版本，底部输入框发问并等待完整输出后汇总。"),
        app("cn_ai_apps", "DeepSeek / 豆包 / Kimi / 通义 / 文小言 / 腾讯元宝 / 智谱清言", ExtCat.AI_BROWSER, listOf("com.deepseek.chat", "com.larus.nova", "com.moonshot.kimichat", "com.aliyun.tongyi", "com.baidu.newapp", "com.tencent.hunyuan.app.chat", "com.zhipuai.qingyan"), listOf("deepseek", "豆包", "kimi", "通义千问", "文心一言", "文小言", "腾讯元宝", "智谱清言"),
            "底部输入框发问，按需点「深度思考/联网搜索」开关，左上角切换历史会话与导出结果。"),
        app("browsers_ext", "夸克 / UC浏览器 / Chrome / Edge / Firefox / Brave / Via", ExtCat.AI_BROWSER, listOf("com.quark.browser", "com.UCMobile", "com.android.chrome", "com.microsoft.emmx", "org.mozilla.firefox", "com.brave.browser", "mark.via"), listOf("夸克", "uc浏览器", "chrome", "edge", "firefox", "brave", "via浏览器"),
            "纯网页阅读/搜索优先用 Sol 内置无头 browser_agent 更快更稳；若用户明确要求用该浏览器打开，则点击地址栏输入 URL 或搜索词。"),
        app("trello_jira_asana", "Trello / Jira / Asana / ClickUp / Monday", ExtCat.WORK, listOf("com.trello", "com.atlassian.android.jira.core", "com.asana.app", "co.mangotechnologies.clickup"), listOf("trello", "jira", "asana", "clickup"),
            "Search boards/tickets, summarize sprint status & assigned issues; confirm before transitioning prod tickets or posting public comments."),
        app("termux_dev", "Termux / GitHub / GitLab", ExtCat.WORK, listOf("com.termux", "com.github.android"), listOf("termux", "github", "gitlab"),
            "Termux 运行安全只读命令（禁止 rm -rf 等高危破坏）；GitHub 查 Repo/PR/Issues/Notifications，合并或提 Issue 前确认。"),
        app("wps_ext", "WPS Office", ExtCat.WORK, listOf("cn.wps.moffice_eng"), listOf("wps", "wps office"),
            "顶栏搜本机与云端文档，支持阅读/编辑/转 PDF；避开稻壳会员付费弹窗，删除或覆盖重要文件前确认。"),
        app("dingtalk_feishu_wecom", "钉钉 / 飞书 / 企业微信", ExtCat.WORK, listOf("com.alibaba.android.rimet", "com.ss.android.lark", "com.tencent.wework"), listOf("钉钉", "飞书", "企业微信", "企微"),
            "顶栏全局搜索联系人/群/文档/审批/日程；查未读摘要、日程与审批进度可直接汇总；打卡/发消息/同意审批/外发文件前必须由用户确认。"),

        // =========================================================================
        // 7. 银行、理财、证券与保险全覆盖 (32 Apps)
        // =========================================================================
        app("icbc_ccb_abc_boc", "工商银行 / 建设银行 / 农业银行 / 中国银行", ExtCat.FINANCE, listOf("com.icbc", "com.chinamworld.main", "com.android.bankabc", "com.chinamworld.bocmbci"), listOf("工商银行", "工行", "建设银行", "建行", "农业银行", "农行", "中国银行", "中行"),
            "顶栏搜索直达「明细/账单/余额/信用卡/定期」；只读查询可直接汇总；遇人脸/指纹/密码或任何转账/还款/买理财必须停下交由用户亲自操作。"),
        app("bocom_psbc", "交通银行 / 邮储银行", ExtCat.FINANCE, listOf("com.bankcomm.Bankcomm", "com.yitong.mbank.psbc"), listOf("交通银行", "交行", "邮储银行", "邮政储蓄"),
            "顶栏直搜「账户明细/信用卡账单/买单吧」；只读查账单可直接汇报；资金划转与密码验证交给用户。"),
        app("cmb_zssh", "招商银行 / 掌上生活", ExtCat.FINANCE, listOf("cmb.pb", "com.cmbchina.ccd.pluto.cmbActivity"), listOf("招商银行", "招行", "掌上生活"),
            "顶栏直搜「收支明细/账单/总资产/朝朝宝」；掌上生活查信用卡账单与积分权益；一切转账/还款/消费分期必须由用户确认。"),
        app("pingan_citic_spdb_cib", "平安口袋银行 / 中信银行 / 浦发银行 / 兴业银行", ExtCat.FINANCE, listOf("com.pingan.paces.ccms", "com.ecitic.bank.mobile", "cn.com.spdb.mobilebank.per", "com.cib.cibmb"), listOf("平安银行", "平安口袋银行", "中信银行", "动卡空间", "浦发银行", "兴业银行"),
            "顶栏直搜「明细/账单/总资产」；只读汇总；所有资金操作与生物验证交由用户操作。"),
        app("cmbc_ceb_hxb_cgb", "民生银行 / 光大银行 / 华夏银行 / 广发银行(发现精彩)", ExtCat.FINANCE, listOf("cn.com.cmbc.newmbank", "com.cebbank.mobile.cemb", "com.hx.mbank", "com.cgbchina.xpt"), listOf("民生银行", "光大银行", "华夏银行", "广发银行", "发现精彩"),
            "顶栏搜账单与账户明细；严禁触碰转账、还款、借贷与改密。"),
        app("city_web_banks", "北京银行 / 上海银行 / 江苏银行 / 宁波银行 / 微众银行 / 网商银行", ExtCat.FINANCE, listOf("com.bob.app", "com.bosc.mobilebank", "com.jsb.bank", "com.nbcb.app", "com.webank.wemoney", "com.mybank.android.phone"), listOf("北京银行", "上海银行", "江苏银行", "宁波银行", "微众银行", "网商银行"),
            "首页查余额/存款/明细；遇登录验证或资金转出必须交由用户操作。"),
        app("unionpay_ecny", "云闪付 / 数字人民币", ExtCat.FINANCE, listOf("com.unionpay", "cn.gov.pbc.dcep"), listOf("云闪付", "数字人民币", "数币"),
            "云闪付查跨行银行卡余额、账单与消费券优惠；付款码与转账严禁自动放行。"),
        app("ths_eastmoney_xueqiu", "同花顺 / 东方财富 / 雪球 / 大智慧", ExtCat.FINANCE, listOf("com.hexin.plat.android", "com.eastmoney.android.berlin", "com.xueqiu.android", "com.android.dazhihui"), listOf("同花顺", "东方财富", "雪球", "大智慧", "看股票", "查行情"),
            "顶栏搜股票代码/基金/指数，查实时涨跌幅、K线、资金流向、财报与公告；仅支持行情研报查询，严禁执行买入/卖出/撤单委托！"),
        app("brokers_cn", "涨乐财富通 / 君弘 / 信e投 / 招证 / 易淘金 / 天天基金 / 蚂蚁财富", ExtCat.FINANCE, listOf("com.lphtsccft", "com.gtja.android", "com.citics.zxt", "com.eastmoney.android.fund", "com.antfortune.wealth"), listOf("涨乐财富通", "华泰证券", "国泰君安", "君弘", "中信证券", "天天基金", "蚂蚁财富", "理财通"),
            "查自选行情、持仓收益与基金净值可直接汇总；一切交易申购赎回必须交由用户操作。"),
        app("futu_tiger_ibkr", "富途牛牛 / 老虎证券 / 盈透证券", ExtCat.FINANCE, listOf("cn.futu.trader", "com.tigerbrokers.stock", "at.interactivebrokers.mobile"), listOf("富途牛牛", "富途", "老虎证券", "ibkr", "盈透"),
            "搜美股/港股代码查实时报价、盘前盘后与财报日历；严禁任何买卖下单。"),
        app("insurance_cn", "平安好车主 / 中国人保 / 中国人寿 / 太平洋保险", ExtCat.FINANCE, listOf("com.pingan.carowner", "com.picc.app", "com.chinalife.app"), listOf("平安好车主", "中国人保", "人保", "中国人寿", "太保"),
            "查保单到期日、违章、救援与洗车券；续保付款与理赔提交前需用户确认。"),
        app("wise_cashapp_coinbase", "Wise / Cash App / Coinbase / Binance", ExtCat.FINANCE, listOf("com.transferwise.android", "com.squareup.cash", "com.coinbase.android", "com.binance.dev"), listOf("wise", "cash app", "coinbase", "binance", "币安"),
            "Read-only balances & live FX/market quotes only; STRICTLY block transfers, trades, withdrawals, and seed/password views."),

        // =========================================================================
        // 8. 音乐、音频、小说与漫画扩展 (24 Apps)
        // =========================================================================
        app("soda_bodian_migu_music", "汽水音乐 / 波点音乐 / 咪咕音乐 / 酷我音乐", ExtCat.AUDIO_READ, listOf("com.luna.music", "cn.kuwo.player", "cmccwm.mobilemusic"), listOf("汽水音乐", "波点音乐", "咪咕音乐", "酷我音乐"),
            "底栏「发现/搜索」搜歌名或歌手直接播放，支持切歌、收藏喜欢与歌单管理；开通VIP前确认。"),
        app("yt_music_tidal", "YouTube Music / Tidal / SoundCloud", ExtCat.AUDIO_READ, listOf("com.google.android.apps.youtube.music", "com.aspiro.tidal", "com.soundcloud.android"), listOf("youtube music", "tidal", "soundcloud"),
            "Search tracks/albums/playlists and play directly; skip subscription upsell modals."),
        app("xiaoyuzhou_fm", "小宇宙 / 蜻蜓FM / 荔枝 / 懒人听书 / 番茄畅听", ExtCat.AUDIO_READ, listOf("io.iftech.android.box", "fm.qingting.qtradio", "com.yibasan.lizhifm", "bubei.tingshu", "com.xs.fm"), listOf("小宇宙", "播客", "蜻蜓fm", "荔枝", "懒人听书", "番茄畅听"),
            "顶栏搜播客节目/单集/有声书，支持倍速、定时关闭、跳转时间点与订阅收藏。"),
        app("fanqie_qimao_novel", "番茄免费小说 / 七猫免费小说 / 起点读书 / 晋江文学城", ExtCat.AUDIO_READ, listOf("com.dragon.read", "com.kmxs.reader", "com.qidian.QDReader", "com.jjwxc.reader"), listOf("番茄小说", "番茄免费小说", "七猫小说", "起点", "起点读书", "晋江", "晋江文学城"),
            "顶栏搜书名/作者，加书架或打开阅读/听书；起点/晋江涉及充值打赏/订阅VIP章节前确认。"),
        app("ireader_qqreader", "掌阅 / QQ阅读 / 书旗小说 / 多看阅读 / Kindle / Audible", ExtCat.AUDIO_READ, listOf("com.chaozh.iReaderFree", "com.qq.reader", "com.shuqi.controller", "com.duokan.reader", "com.amazon.kindle", "com.audible.application"), listOf("掌阅", "qq阅读", "书旗小说", "多看阅读", "kindle", "audible"),
            "顶栏搜书名加书架/续读/听书，购书前由用户确认。"),
        app("dedao_fandeng", "得到 / 帆书(樊登读书)", ExtCat.AUDIO_READ, listOf("com.luojilab.player", "io.dushu.fandengreader"), listOf("得到app", "得到听书", "樊登读书", "帆书"),
            "顶栏搜书名/课程名，播听书音频或看文稿摘要；购课前确认。"),
        app("comics_apps", "哔哩哔哩漫画 / 快看漫画 / 腾讯动漫 / Webtoon", ExtCat.AUDIO_READ, listOf("com.bilibili.comic", "com.kuaikan.comic", "com.qq.ac.android", "com.naver.linewebtoon"), listOf("b站漫画", "哔哩哔哩漫画", "快看漫画", "腾讯动漫", "webtoon"),
            "顶栏搜漫画名，追漫/选话阅读；解锁付费章节前确认。"),

        // =========================================================================
        // 9. 政务、运营商、快递、修图剪辑与效率工具扩展 (36 Apps)
        // =========================================================================
        app("tmri_12123", "交管12123", ExtCat.GOV_UTIL, listOf("com.tmri.app.main"), listOf("交管12123", "12123", "查违章", "电子驾照"),
            "首页直看机动车违法、驾驶证记分、电子驾驶证与年检到期日；处理违章扣分、缴罚款与选号前必须由用户亲自确认。"),
        app("tax_cn", "个人所得税", ExtCat.GOV_UTIL, listOf("cn.gov.tax.its"), listOf("个人所得税", "个税app", "专项附加扣除", "年度汇算"),
            "首页查收入纳税明细、专项附加扣除与汇算进度；人脸验证、申诉与退税/补税提交严格交由用户确认。"),
        app("gov_national_social", "国家政务服务 / 掌上12333 / 国家医保 / 电子社保卡 / 国家反诈中心", ExtCat.GOV_UTIL, listOf("cn.gjzwfw.gov", "com.neusoft.tax", "cn.hsa.app", "cn.hrss.sscard", "com.hicorenational.antifraud"), listOf("国家政务", "12333", "国家医保", "医保电子凭证", "电子社保卡", "国家反诈中心"),
            "顶栏搜索直达医保余额、参保记录、缴费明细或码证展示；刷脸认证与业务办理提交交由用户确认。"),
        app("provincial_gov", "粤省事 / 随申办 / 京通 / 苏服办 / 天府通办 / 渝快办 / 闽政通 / 爱山东", ExtCat.GOV_UTIL, listOf("com.tencent.yueshengshi", "com.wondersgroup.hs.shanghai", "com.jingtong.app", "com.jszwfw.app", "com.sczwfw.app", "com.cqzwfw.app"), listOf("粤省事", "随申办", "京通", "苏服办", "天府通办", "渝快办", "闽政通", "爱山东", "鄂汇办", "津心办"),
            "顶栏搜社保/公积金/健康证/户政/亮证；实名刷脸与业务提交交由用户亲自确认。"),
        app("power_grid_cn", "网上国网 / 南网在线", ExtCat.GOV_UTIL, listOf("com.sgcc.wsgw.cn", "com.csg.palmhall"), listOf("网上国网", "南网在线", "查电费", "交电费"),
            "首页直看剩余电费余额、日用电量与月度账单；电费充值付款前必须由用户确认。"),
        app("sf_cainiao_express", "顺丰速运 / 菜鸟 / 京东快递 / 中通 / 圆通 / 申通 / 韵达 / 极兔 / EMS / 德邦", ExtCat.GOV_UTIL, listOf("com.sf.activity", "com.cainiao.wireless", "com.jd.jdlite.express", "com.zto.app", "com.yto.app", "com.sto.app", "com.yunda.app", "com.jtexpress.app", "com.ems.app", "com.deppon.app"), listOf("顺丰", "顺丰速运", "菜鸟", "菜鸟裹裹", "京东快递", "中通", "圆通", "申通", "韵达", "极兔", "邮政ems", "德邦"),
            "首页直看「待取件(含取件码)/运输中」包裹或顶栏输单号查最新物流轨迹；下单寄件与支付运费前确认。"),
        app("jianying_capcut", "剪映 / CapCut / 必剪 / 快影", ExtCat.GOV_UTIL, listOf("com.lemon.lv", "com.lemon.lvoverseas", "com.bilibili.studio", "com.kwai.videoeditor"), listOf("剪映", "capcut", "必剪", "快影"),
            "首页点「开始创作」或「剪同款」选素材导入，支持识别字幕、滤镜、配乐与导出分辨率设置；开通 VIP 前确认。"),
        app("meitu_xingtu", "美图秀秀 / 醒图 / 轻颜相机 / 黄油相机 / Snapseed / Lightroom / Canva", ExtCat.GOV_UTIL, listOf("com.mt.mtxx.mtxx", "com.xt.retouch", "com.gorgeous.lite", "com.by.butter.camera", "com.niksoftware.snapseed", "com.adobe.lrmobile", "com.canva.editor"), listOf("美图秀秀", "醒图", "轻颜相机", "黄油相机", "snapseed", "lightroom", "canva", "可画"),
            "首页点「图片美化/导入」选照片调滤镜/裁切/人像/文字后保存导出；关闭 VIP 付费弹窗。"),
        app("camscanner_baimiao", "扫描全能王 / 白描", ExtCat.GOV_UTIL, listOf("com.intsig.camscanner", "com.uzero.baimiao"), listOf("扫描全能王", "白描", "文档扫描"),
            "选拍照扫描或相册导入，自动切边增强转 PDF/OCR 文字提取；关闭试用付费弹窗。"),
        app("weather_todo_tools", "墨迹天气 / 彩云天气 / 滴答清单 / 番茄ToDo / Forest / ToDesk", ExtCat.GOV_UTIL, listOf("com.moji.mjweather", "com.icoolme.android.weather", "com.nowcasting.activity", "com.ticktick.task", "com.plan.kot32.tomatotime", "cc.forestapp", "youqu.android.todesk"), listOf("墨迹天气", "彩云天气", "滴答清单", "ticktick", "番茄todo", "forest", "todesk", "远程桌面"),
            "天气类直看分钟级降水/24h温度/空气质量并跳过广告；待办类顶栏搜任务、新建待办或开启专注计时；ToDesk 查设备列表并按需发起远控（输入远控密码/隐私确认交由用户）。"),
        app("smart_home_iot", "米家 / 华为智慧生活 / 小度 / 天猫精灵", ExtCat.GOV_UTIL, listOf("com.xiaomi.smarthome", "com.huawei.smarthome", "com.baidu.duer.superapp", "com.alibaba.ailabs.tg"), listOf("米家", "小米米家", "智能家居", "智慧生活", "小度", "天猫精灵"),
            "首页按房间/设备卡片直看温湿度、开关与电量，支持开关灯/空调/扫地机/场景模式；门锁开锁或安防撤防前必须由用户确认。"),
        app("coin_rebate_apps", "淘特 / 返利 / 红果免费短剧 / 番茄小说 / 翼支付", ExtCat.ECOMMERCE, listOf("com.taobao.litetao", "com.fanli.android.fans", "com.phoenix.read", "com.dragon.read", "com.chinatelecom.bestpayclient"), listOf("淘特", "返利", "返利网", "红果短剧", "红果免费短剧", "番茄小说", "翼支付"),
            "撸金币/领福利/签到/看短剧/领券任务：进底栏「福利/赚钱/我的」按序完成签到、开宝箱、浏览与看广告倒计时任务（遇倒计时耐心等待完成后点×关闭，广告跳出外部 App 立即返回）；返利/淘特比价先关红包弹窗；翼支付查账单余额可直接读，付款转账前严格确认。"),
        app("password_managers", "1Password / Bitwarden / Authenticator", ExtCat.GOV_UTIL, listOf("com.onepassword.android", "com.x8bit.bitwarden", "com.google.android.apps.authenticator2"), listOf("1password", "bitwarden", "身份验证器", "authenticator"),
            "【极高敏密码库】严禁读取、截屏回传或外发任何密码/2FA 密钥，立即暂停交由用户亲自查看与填充！"),

        // =========================================================================
        // 10. 医疗、健康与运动扩展 (14 Apps)
        // =========================================================================
        app("keep_run_fitness", "Keep / 悦跑圈 / 咕咚 / Strava / 薄荷健康 / 美柚", ExtCat.HEALTH, listOf("com.gotokeep.keep", "co.runner.app", "com.codoon.gps", "com.strava", "com.boohee.one", "com.lingan.seeyou"), listOf("keep", "悦跑圈", "咕咚", "strava", "薄荷健康", "美柚"),
            "切「运动/记录/数据」查跑步里程、热量、睡眠与课程计划；开启训练可直接执行，开通会员前确认。"),
        app("medical_apps_cn", "丁香医生 / 好大夫在线 / 微医 / 京东健康 / 阿里健康(医鹿) / 平安健康 / 春雨医生", ExtCat.HEALTH, listOf("cn.dxy.android.aspirin", "com.haodf.android", "com.greenline.guahao", "com.jd.jdhealth", "com.alihealth.app", "com.pajk.ps", "me.chunyu.ChunyuDoctor"), listOf("丁香医生", "好大夫", "微医", "京东健康", "阿里健康", "医鹿", "平安健康", "春雨医生"),
            "顶栏搜疾病科普、医院科室或药品说明书；挂号预约、在线问诊付款与购药提交必须严格由用户亲自确认。"),
        app("oppo_samsung_health", "OPPO健康 / 三星健康 / 乐心健康", ExtCat.HEALTH, listOf("com.heytap.health", "com.sec.android.app.shealth"), listOf("oppo健康", "三星健康", "samsung health"),
            "首页查步数、心率、睡眠与血氧汇总报告。"),

        // =========================================================================
        // 11. 招聘、房产与全品牌汽车/车联网扩展 (26 Apps)
        // =========================================================================
        app("jobs_cn", "BOSS直聘 / 智联招聘 / 前程无忧 / 猎聘 / 拉勾 / 实习僧 / 牛客", ExtCat.CAREER_AUTO, listOf("com.hpbr.bosszhipin", "com.zhaopin.social", "com.job.android", "com.lietou.mishu", "com.alpha.lagouapk", "com.shixiseng.app", "com.nowcoder.app.florida"), listOf("boss直聘", "智联招聘", "前程无忧", "51job", "猎聘", "拉勾", "实习僧", "牛客"),
            "顶栏搜岗位关键词，按城市/薪资/经验/学历筛选并整理岗位 JD 与面试真题；打招呼发消息与投递简历前必须由用户确认。"),
        app("housing_cn", "贝壳找房 / 链家 / 安居客 / 自如 / 58同城 / 房天下", ExtCat.CAREER_AUTO, listOf("com.lianjia.beike", "com.homelink.android", "com.anjuke.android.app", "com.ziroom.ziroomcustomer", "com.wuba", "com.soufun.app"), listOf("贝壳找房", "贝壳", "链家", "安居客", "自如", "58同城", "房天下"),
            "顶栏搜小区/地铁站，切「二手房/租房/新房」按总价/租金/户型/朝向筛选并对比挂牌价；留手机号预约看房前必须确认。"),
        app("auto_media_cn", "懂车帝 / 汽车之家 / 易车 / 瓜子二手车", ExtCat.CAREER_AUTO, listOf("com.ss.android.auto", "com.cubic.autohome", "com.yiche.autoeasy", "com.ganji.android.haoche_c"), listOf("懂车帝", "汽车之家", "易车", "瓜子二手车"),
            "顶栏搜车型查配置参数、真实车主口碑、实测续航与落地成交价对比；切勿自动填手机号留资或预约试驾（需用户确认）。"),
        app("ev_apps_cn_ext", "小米汽车 / 小鹏汽车 / 鸿蒙智行(AITO问界) / 极氪 / 吉利银河 / 领克 / 深蓝 / 零跑 / 智己 / 阿维塔 / 乐道 / 腾势 / 方程豹", ExtCat.CAREER_AUTO, listOf("com.mi.car.mobile", "com.xiaopeng.mycarinfo", "com.huawei.hms.car", "com.zeekrlife.mobile", "com.geely.galaxy", "com.lynkco.app", "com.deepal.app", "com.leapmotor.app", "com.im.app", "com.avatr.app", "com.onvo.app", "com.denza.app"), listOf("小米汽车", "su7", "yu7", "小鹏", "小鹏汽车", "问界", "鸿蒙智行", "极氪", "zeekr", "吉利银河", "领克", "深蓝汽车", "零跑", "智己", "阿维塔", "乐道", "腾势", "方程豹"),
            "「爱车/车控」页直看电量/续航/胎压/定位与充电进度；远程开空调可按指令操作，解锁车门/开后备箱/远程控车/订车前必须经用户确认！"),
        app("bba_car_apps", "My BMW / Mercedes me / 一汽奥迪 / 大众超级App", ExtCat.CAREER_AUTO, listOf("de.bmw.connected.mobile20.cn", "com.daimler.ris.mercedesme.cn.android", "com.fawvw.audi"), listOf("my bmw", "宝马app", "奔驰app", "mercedes me", "奥迪app"),
            "查车辆续航、保养与位置；远程解锁与启动前必须由用户确认。"),

        // =========================================================================
        // 12. 教育、词典、翻译与考证扩展 (20 Apps)
        // =========================================================================
        app("k12_exam_cn", "作业帮 / 小猿搜题 / 粉笔 / 中公 / 华图 / 学习通(超星) / 雨课堂 / 智慧树 / 中国大学MOOC", ExtCat.EDUCATION, listOf("com.baidu.homework", "com.fenbi.android.solar", "com.fenbi.android.servant", "com.chaoxing.mobile", "com.xuetangx.ykt", "com.able.wisdomtree", "com.netease.edu.ucmooc"), listOf("作业帮", "小猿搜题", "粉笔", "学习通", "超星", "雨课堂", "智慧树", "中国大学mooc", "慕课"),
            "顶栏搜课程/题目/公考资料，查看章节作业、截止时间与错题解析；提交考试答卷与购课前由用户确认。"),
        app("vocab_dict_apps", "百词斩 / 墨墨背单词 / 不背单词 / 扇贝 / 多邻国 / 欧路词典 / 有道词典 / DeepL / 百度翻译 / 驾考宝典", ExtCat.EDUCATION, listOf("com.jiongji.andriod.card", "com.maimemo.android.momo", "cn.com.langeasy.LangEasyLexis", "com.shanbay.sentence", "com.duolingo", "com.eusoft.eudic", "com.youdao.dict", "com.deepl.mobiletranslator", "com.baidu.translate", "com.handsgo.jiakao.android"), listOf("百词斩", "墨墨背单词", "不背单词", "扇贝单词", "多邻国", "duolingo", "欧路词典", "有道词典", "deepl", "百度翻译", "驾考宝典"),
            "顶栏搜词条/例句/译文，或查背词打卡进度与科目一/四错题集；购VIP前确认。"),

        // =========================================================================
        // 13. 热门手游与棋牌全覆盖 (24 Apps)
        // =========================================================================
        app("games_action_fps", "绝区零 / 鸣潮 / 暗区突围 / 三角洲行动 / 穿越火线手游 / 火影忍者 / 永劫无间手游 / 无畏契约手游", ExtCat.SYSTEM_GAME, listOf("com.miHoYo.Nap", "com.kurogame.mingchao", "com.tencent.mf.uam", "com.tencent.tmgp.dfm", "com.tencent.tmgp.cf", "com.tencent.KiHan", "com.netease.l22"), listOf("绝区零", "鸣潮", "暗区突围", "三角洲行动", "cf手游", "穿越火线", "火影忍者手游", "永劫无间手游", "无畏契约手游"),
            "横屏动作/射击游戏：优先结合 OCR 按钮坐标 + 游戏热区坐标点击进入对局/领日常，对局中用 realtime_play(genre=\"moba_arpg\" 或 \"fps\") 或多指触控操控；严禁触碰商城充值/抽卡付费！"),
        app("games_casual_board", "开心消消乐 / 地铁跑酷 / 植物大战僵尸2 / 我的世界 / 迷你世界 / 第五人格 / 光遇 / 元梦之星", ExtCat.SYSTEM_GAME, listOf("com.happyelements.AndroidAnimal", "com.kiloo.subwaysurf", "com.ea.game.pvz2_row", "com.mojang.minecraftpe", "com.miniworld.game", "com.netease.dwrg", "com.netease.sky", "com.tencent.letsgo"), listOf("开心消消乐", "消消乐", "地铁跑酷", "植物大战僵尸", "我的世界", "minecraft", "迷你世界", "第五人格", "光遇", "元梦之星"),
            "休闲/益智/跑酷：结合画面空间热区与 OCR 按钮，消消乐用 ui_gesture(drag) 交换相邻色块，跑酷用 realtime_play(genre=\"arcade_runner\")；严禁触碰内购充值。"),
        app("games_rpg_slg_card", "问道手游 / 明日方舟 / 阴阳师 / 梦幻西游 / 三国志战略版 / 率土之滨 / 逆水寒手游 / 恋与深空 / 闪耀暖暖", ExtCat.SYSTEM_GAME, listOf("com.gbits.atm", "com.gbits.atm.samsung", "com.hypergryph.arknights", "com.netease.onmyoji", "com.netease.my", "com.aligames.sgzzlb", "com.netease.stzb", "com.netease.nshm", "com.papegames.lysk.cn", "com.papegames.nn4.cn"), listOf("问道", "问道手游", "明日方舟", "阴阳师", "梦幻西游", "三国志战略版", "率土之滨", "逆水寒", "恋与深空", "闪耀暖暖"),
            "回合/策略/养成：结合 OCR 坐标与游戏热区清日常、自动寻路、领邮件、收菜与自动战斗；严禁触碰首充/商城充值、抽卡消耗珍稀货币或分解高星装备！"),
        app("games_card_mahjong", "腾讯欢乐麻将 / JJ斗地主 / 微乐麻将 / 弈客围棋 / 部落冲突 / 皇室战争 / 荒野乱斗 / Roblox", ExtCat.SYSTEM_GAME, listOf("com.tencent.tmgp.mahjong", "cn.jj", "com.weile.mahjong", "com.yikeweiqi.yike", "com.supercell.clashofclans", "com.supercell.clashroyale", "com.supercell.brawlstars", "com.roblox.client"), listOf("欢乐麻将", "jj斗地主", "微乐麻将", "弈客围棋", "部落冲突", "皇室战争", "荒野乱斗", "roblox"),
            "棋牌/卡牌：结合 OCR 牌面坐标与 ui_tap_sequence 快速选牌出牌/碰杠胡；策略游戏读顶栏资源并收菜/布阵；严禁购买钻石筹码！"),
        app("ai_assistants_ext", "Grok / Gemini / ChatGPT / DeepSeek / Kimi / 豆包", ExtCat.WORK, listOf("ai.x.grok", "com.google.android.apps.bard", "com.openai.chatgpt", "com.deepseek.chat", "com.moonshot.kimichat", "com.larus.nova"), listOf("grok", "gemini", "chatgpt", "deepseek", "kimi", "豆包"),
            "首页底部输入框直接输入问题发送，等待流式输出完成后读取完整回答；支持新建对话与切换历史会话。"),

        // =========================================================================
        // 14. 系统内置核心应用 (10 Apps)
        // =========================================================================
        app("android_settings_ext", "系统设置", ExtCat.SYSTEM_GAME, listOf("com.android.settings", "com.miui.securitycenter", "com.coloros.safecenter"), listOf("系统设置", "手机设置", "设置", "settings"),
            "优先用顶部搜索框直搜目标开关（如「无障碍/通知/应用管理/热点/护眼/字体」），省去逐层翻找；修改锁屏密码/恢复出厂/格式化前严禁自动执行。"),
        app("android_gallery_camera", "系统相册 / 相机 / 文件管理 / 三星笔记 / 备忘录 / 日历 / 时钟 / 计算器 / 录音机", ExtCat.SYSTEM_GAME, listOf("com.miui.gallery", "com.google.android.apps.photos", "com.sec.android.gallery3d", "com.coloros.gallery3d", "com.huawei.photos", "com.android.deskclock", "com.sec.android.app.clockpackage", "com.android.calendar", "com.samsung.android.calendar", "com.samsung.android.app.notes", "com.sec.android.app.popupcalculator", "com.android.fileexplorer"), listOf("相册", "图库", "google photos", "相机", "时钟", "三星时钟", "日历", "三星日历", "备忘录", "三星笔记", "计算器", "三星计算器", "文件管理", "录音机"),
            "查闹钟/日程优先 sys_action 直达；相册与文件管理善用顶部搜索/分类相册；批量删除照片或清空回收站前必须确认。"),
    )

    /** Exact friendly package names for extended apps (avoids sibling mislabeling). */
    val EXTENDED_EXACT_PACKAGE_NAMES: Map<String, String> = mapOf(
        "com.zhihu.android" to "知乎",
        "com.baidu.tieba" to "百度贴吧",
        "com.hupu.games" to "虎扑",
        "gov.pianzong.androidnga" to "NGA玩家社区",
        "com.coolapk.market" to "酷安",
        "com.ruguoapp.jike" to "即刻",
        "com.taou.maimai" to "脉脉",
        "com.facebook.katana" to "Facebook",
        "com.facebook.orca" to "Messenger",
        "com.snapchat.android" to "Snapchat",
        "com.instagram.barcelona" to "Threads",
        "xyz.blueskyweb.app" to "Bluesky",
        "org.thoughtcrime.securesms" to "Signal",
        "com.ss.android.ugc.live" to "抖音火山版",
        "com.phoenix.read" to "红果免费短剧",
        "com.dianzhong.hema" to "河马剧场",
        "com.sohu.sohuvideo" to "搜狐视频",
        "com.cmcc.cmvideo" to "咪咕视频",
        "com.cctv.yangshipin.app.androidp" to "央视频",
        "com.disney.disneyplus" to "Disney+",
        "com.amazon.avod.thirdpartyclient" to "Prime Video",
        "tv.twitch.android.app" to "Twitch",
        "com.tmall.wireless" to "天猫",
        "com.achievo.vipshop" to "唯品会",
        "com.shizhuang.duapp" to "得物",
        "com.taobao.idlefish" to "闲鱼",
        "com.wuba.zhuanzhuan" to "转转",
        "com.suning.mobile.ebuy" to "苏宁易购",
        "com.xiaomi.shop" to "小米商城",
        "com.vmall.client" to "华为商城",
        "com.yaya.zone" to "叮咚买菜",
        "com.meituan.retail.v.android" to "小象超市",
        "com.pupumall.customer" to "朴朴超市",
        "cn.samsclub.app" to "山姆会员商店",
        "com.smzdm.client.android" to "什么值得买",
        "com.alibaba.wireless" to "1688",
        "com.einnovation.temu" to "Temu",
        "com.zzkko" to "SHEIN",
        "com.yek.android.kfc.activitys" to "肯德基",
        "com.mcdonalds.gma.cn" to "麦当劳",
        "com.starbucks.cn" to "星巴克",
        "com.lucky.luckyclient" to "瑞幸咖啡",
        "com.cotti.coffee" to "库迪咖啡",
        "com.chagee.app" to "霸王茶姬",
        "com.heytea.android" to "喜茶",
        "com.mxbc.mxsa" to "蜜雪冰城",
        "com.haidilao" to "海底捞",
        "com.sankuai.movie" to "猫眼",
        "com.taobao.movie.android" to "淘票票",
        "cn.damai" to "大麦",
        "com.tencent.map" to "腾讯地图",
        "com.t3go.passenger" to "T3出行",
        "cn.caocaokeji.user" to "曹操出行",
        "com.jingyao.easybike" to "哈啰",
        "com.umetrip.android.msky.app" to "航旅纵横",
        "com.htinns" to "华住会",
        "com.atour.life" to "亚朵",
        "com.teld.app" to "特来电",
        "com.wanbang.starcharge" to "星星充电",
        "com.ygkj.chelaile.standard" to "车来了",
        "com.tencent.wemeet.app" to "腾讯会议",
        "us.zoom.videomeetings" to "Zoom",
        "com.microsoft.teams" to "Microsoft Teams",
        "com.tencent.docs" to "腾讯文档",
        "com.yuque.mobile.android.app" to "语雀",
        "md.obsidian" to "Obsidian",
        "com.alicloud.databox" to "阿里云盘",
        "com.tencent.androidqqmail" to "QQ邮箱",
        "com.netease.mail" to "网易邮箱大师",
        "com.openai.chatgpt" to "ChatGPT",
        "com.anthropic.claude" to "Claude",
        "com.deepseek.chat" to "DeepSeek",
        "com.larus.nova" to "豆包",
        "com.moonshot.kimichat" to "Kimi",
        "com.icbc" to "中国工商银行",
        "com.chinamworld.main" to "中国建设银行",
        "com.android.bankabc" to "中国农业银行",
        "com.chinamworld.bocmbci" to "中国银行",
        "com.bankcomm.Bankcomm" to "交通银行",
        "cmb.pb" to "招商银行",
        "com.unionpay" to "云闪付",
        "com.hexin.plat.android" to "同花顺",
        "com.eastmoney.android.berlin" to "东方财富",
        "com.xueqiu.android" to "雪球",
        "com.luna.music" to "汽水音乐",
        "io.iftech.android.box" to "小宇宙",
        "com.dragon.read" to "番茄免费小说",
        "com.qidian.QDReader" to "起点读书",
        "com.tmri.app.main" to "交管12123",
        "cn.gov.tax.its" to "个人所得税",
        "com.sgcc.wsgw.cn" to "网上国网",
        "com.sf.activity" to "顺丰速运",
        "com.cainiao.wireless" to "菜鸟",
        "com.lemon.lv" to "剪映",
        "com.mt.mtxx.mtxx" to "美图秀秀",
        "com.xt.retouch" to "醒图",
        "com.intsig.camscanner" to "扫描全能王",
        "com.gotokeep.keep" to "Keep",
        "com.hpbr.bosszhipin" to "BOSS直聘",
        "com.lianjia.beike" to "贝壳找房",
        "com.ss.android.auto" to "懂车帝",
        "com.xiaopeng.mycarinfo" to "小鹏汽车",
        "com.zeekrlife.mobile" to "极氪",
        "com.mi.car.mobile" to "小米汽车",
        "com.daimler.ris.mercedesme.cn.android" to "Mercedes me",
        "com.xiaomi.smarthome" to "米家",
        "com.taobao.litetao" to "淘特",
        "com.fanli.android.fans" to "返利",
        "com.chinatelecom.bestpayclient" to "翼支付",
        "com.hunantv.imgo.samsung" to "芒果TV",
        "com.baidu.netdisk.samsung" to "百度网盘",
        "com.icoolme.android.weather" to "墨迹天气",
        "youqu.android.todesk" to "ToDesk",
        "ai.x.grok" to "Grok",
        "com.google.android.apps.bard" to "Gemini",
        "com.gbits.atm" to "问道手游",
        "com.gbits.atm.samsung" to "问道手游",
        "com.samsung.android.app.notes" to "三星笔记",
        "com.samsung.android.calendar" to "三星日历",
        "com.sec.android.app.clockpackage" to "三星时钟",
        "com.sec.android.app.popupcalculator" to "三星计算器",
        "com.sec.android.app.shealth" to "三星健康",
        "com.miHoYo.Nap".lowercase() to "绝区零",
        "com.kurogame.mingchao" to "鸣潮",
        "com.tencent.mf.uam" to "暗区突围",
        "com.tencent.tmgp.dfm" to "三角洲行动",
        "com.happyelements.AndroidAnimal" to "开心消消乐",
        "com.hypergryph.arknights" to "明日方舟",
        "com.netease.onmyoji" to "阴阳师",
        "com.tencent.tmgp.mahjong" to "腾讯欢乐麻将",
    )

    /**
     * Deterministic 1-Step Deep-Link Teleport Registry:
     * Given an app name/package + search query (or action), returns a verified Android URI scheme
     * that lands directly on the target search/feature screen in ~300ms (skipping 3–5 splash & nav rounds!).
     */
    fun resolveDirectSearchUri(appNameOrPkg: String, query: String): String? {
        val key = appNameOrPkg.trim().lowercase()
        val q = query.trim()
        if (key.isEmpty() || q.isEmpty()) return null
        val enc = runCatching { URLEncoder.encode(q, "UTF-8") }.getOrDefault(q)
        return when {
            key.contains("taobao") || key.contains("淘宝") || key.contains("天猫") ->
                "taobao://s.m.taobao.com/h5?q=$enc"
            key.contains("jingdong") || key.contains("京东") ->
                "openapp.jdmobile://virtual?params=%7B%22category%22%3A%22jump%22%2C%22des%22%3A%22productList%22%2C%22keyWord%22%3A%22$enc%22%7D"
            key.contains("xhs") || key.contains("小红书") ->
                "xhsdiscover://search/result?keyword=$enc"
            key.contains("bili") || key.contains("哔哩") || key.contains("b站") ->
                "bilibili://search?keyword=$enc"
            key.contains("aweme") || key.contains("抖音") ->
                "snssdk1128://search?keyword=$enc"
            key.contains("zhihu") || key.contains("知乎") ->
                "zhihu://search?q=$enc"
            key.contains("weibo") || key.contains("微博") ->
                "sinaweibo://searchall?q=$enc"
            key.contains("meituan") || key.contains("美团") ->
                "imeituan://www.meituan.com/search?q=$enc"
            key.contains("dianping") || key.contains("大众点评") ->
                "dianping://searchshoplist?keyword=$enc"
            key.contains("minimap") || key.contains("高德") ->
                "androidamap://poi?sourceApplication=solnext&keywords=$enc&dev=0"
            key.contains("baidumap") || key.contains("百度地图") ->
                "baidumap://map/place/search?query=$enc"
            key.contains("cloudmusic") || key.contains("网易云") ->
                "orpheus://search?keyword=$enc"
            key.contains("qqmusic") || key.contains("qq音乐") ->
                "qqmusic://qq.com/ui/openUrl?p=%7B%22url%22%3A%22https%3A%2F%2Fy.qq.com%2Fn%2Fryqq%2Fsearch%3Fw%3D$enc%22%7D"
            key.contains("youtube") || key.contains("油管") ->
                "https://www.youtube.com/results?search_query=$enc"
            key.contains("spotify") ->
                "spotify:search:$enc"
            key.contains("google.android.apps.maps") || key.contains("谷歌地图") ->
                "geo:0,0?q=$enc"
            key.contains("idlefish") || key.contains("闲鱼") ->
                "fleamarket://search?keyword=$enc"
            key.contains("smzdm") || key.contains("值得买") ->
                "smzdm://search?keyword=$enc"
            key.contains("ctrip") || key.contains("携程") ->
                "ctrip://wireless/h5?type=5&url=https%3A%2F%2Fm.ctrip.com%2Fwebapp%2Fyou%2Fsearch%2F%3Fkeyword%3D$enc"
            key.contains("gifmaker") || key.contains("快手") ->
                "kwai://search?keyword=$enc"
            key.contains("pinduoduo") || key.contains("拼多多") ->
                "pinduoduo://com.xunmeng.pinduoduo/search_result.html?search_key=$enc"
            key.contains("qiyi") || key.contains("爱奇艺") ->
                "iqiyi://mobile/search?key=$enc"
            key.contains("qqlive") || key.contains("腾讯视频") ->
                "tenvideo2://?action=7&search_key=$enc"
            key.contains("imgo") || key.contains("芒果") ->
                "imgotv://search?keyword=$enc"
            key.contains("ximalaya") || key.contains("喜马拉雅") ->
                "iting://open?msg_type=13&keyword=$enc"
            key.contains("quark") || key.contains("夸克") ->
                "quark://search?q=$enc"
            key.contains("searchbox") || key.contains("百度") ->
                "baiduboxapp://v1/easybrowse/open?url=https%3A%2F%2Fwww.baidu.com%2Fs%3Fwd%3D$enc"
            key.contains("github") ->
                "https://github.com/search?q=$enc"
            else -> null
        }
    }
}
