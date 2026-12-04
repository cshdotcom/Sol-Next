/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.core.graph

import java.net.URLEncoder

/**
 * Top Mainstream Domestic & Global App Deep-Link Instant Teleport Catalog (Sol Next v6.5.2).
 *
 * Covers 100+ mainstream apps across E-Commerce, Local Life, Social, Short/Long Video, Music,
 * Maps/Navigation, Finance/Banking, Real Estate, Automotive, Tools, and System Utilities.
 * Jumps straight into search results, navigation routes, payment/transit/QR codes, or specific pages
 * via `am start --display <vdId> -a android.intent.action.VIEW -d "<uri>"` in ~250ms, bypassing
 * splash screens + home feed + search box tap + keyboard typing (saving 3–5 LLM rounds / 6–15s).
 */
object SolDeepLinkCatalog {

    data class ResolvedDeepLink(
        val appLabel: String,
        val uri: String,
        val fallbackAppQuery: String,
        val description: String,
    )

    private fun enc(raw: String): String =
        runCatching { URLEncoder.encode(raw.trim(), "UTF-8").replace("+", "%20") }.getOrDefault(raw.trim())

    private fun escJson(raw: String): String =
        raw.trim().replace("\\", "\\\\").replace("\"", "\\\"")

    private val MULTI_CLAUSE_BLOCKER = Regex(
        "(然后|并且|接着|再去|再把|最后|对比|比较|筛选|排序|发给|发送|下单|购买|付款(?!码)|支付(?!宝)|转账|提现|删除|卸载|清空|截图|总结|整理|列出|告诉我|几个|多少钱|价格|评价|评论|点赞|收藏)",
    )

    /**
     * Resolves an explicit target (`app` or raw `scheme://...` / `https://...`) + optional `query`
     * into a ready-to-launch Android VIEW URI.
     */
    fun resolve(rawTarget: String, rawQuery: String = ""): ResolvedDeepLink? {
        val target = rawTarget.trim()
        val query = rawQuery.trim()
        if (target.isEmpty()) return null

        // Direct raw URI scheme or web URL passthrough
        if (Regex("^[a-zA-Z][a-zA-Z0-9+.-]*://.+").matches(target)) {
            return ResolvedDeepLink(
                appLabel = target.substringBefore("://"),
                uri = target,
                fallbackAppQuery = "",
                description = "直达 URI：$target",
            )
        }

        // Normalize package names & aliases (e.g. "com.taobao.taobao", "tb", "点评", "油管") to canonical app name!
        val normalizedTarget = SolInstantIntentLauncher.exactApp(target)?.canonical ?: target
        val low = normalizedTarget.lowercase()
        val q = enc(query)
        val cleanNavDest = query.replace(Regex("""^(?:导航去|导航到|路线去|路线到|怎么去)\s*"""), "").trim()
        val navQ = enc(cleanNavDest.ifEmpty { query })
        return when {
            // ==========================================
            // 1. MAPS, NAVIGATION & TRAVEL
            // ==========================================
            low.contains("高德") || low == "amap" -> {
                val wantsRoute = query.contains("导航") || query.contains("路线") || query.contains("怎么走") || low.contains("导航")
                val uri = when {
                    query.contains("路况") || low.contains("路况") -> "amapuri://openFeature?featureName=Traffic"
                    query.isNotEmpty() && wantsRoute -> "amapuri://route/plan/?sourceApplication=solnext&dname=$navQ&dev=0&t=0"
                    query.isNotEmpty() -> "androidamap://poi?sourceApplication=solnext&keywords=$navQ&dev=0"
                    else -> "amapuri://openFeature?featureName=OnRideNavi"
                }
                ResolvedDeepLink("高德地图", uri, "高德地图", if (query.isNotEmpty()) "高德直达：${cleanNavDest.ifEmpty { query }}" else "打开高德地图")
            }
            low.contains("百度地图") || low == "baidumap" -> {
                val wantsRoute = query.contains("导航") || query.contains("路线") || query.contains("怎么走") || low.contains("导航")
                val uri = when {
                    query.isNotEmpty() && wantsRoute -> "baidumap://map/direction?destination=$navQ&mode=driving&src=solnext"
                    query.isNotEmpty() -> "baidumap://map/place/search?query=$navQ&src=solnext"
                    else -> "baidumap://map/show"
                }
                ResolvedDeepLink("百度地图", uri, "百度地图", if (query.isNotEmpty()) "百度地图直达：${cleanNavDest.ifEmpty { query }}" else "打开百度地图")
            }
            low.contains("腾讯地图") || low == "qqmap" -> {
                val uri = if (query.isNotEmpty()) "qqmap://map/search?keyword=$q&referer=solnext" else "qqmap://map/marker"
                ResolvedDeepLink("腾讯地图", uri, "腾讯地图", if (query.isNotEmpty()) "腾讯地图搜索：$query" else "打开腾讯地图")
            }
            low.contains("滴滴") || low == "didi" -> {
                ResolvedDeepLink("滴滴出行", "diditaxi://", "滴滴出行", "打开滴滴出行")
            }
            low.contains("花小猪") -> {
                ResolvedDeepLink("花小猪打车", "huaxiaozhu://", "花小猪打车", "打开花小猪打车")
            }
            low.contains("哈啰") || low.contains("哈罗") -> {
                ResolvedDeepLink("哈啰", "hellobike://", "哈啰", "打开哈啰")
            }
            low.contains("t3") -> {
                ResolvedDeepLink("T3出行", "t3://", "T3出行", "打开T3出行")
            }
            low.contains("携程") || low == "ctrip" -> {
                val uri = if (query.isNotEmpty()) "ctrip://wireless/search?keyword=$q" else "ctrip://wireless/"
                ResolvedDeepLink("携程", uri, "携程旅行", if (query.isNotEmpty()) "携程直搜：$query" else "打开携程")
            }
            low.contains("去哪儿") || low == "qunar" -> {
                val uri = if (query.isNotEmpty()) "qunarphone://search?keyword=$q" else "qunarphone://"
                ResolvedDeepLink("去哪儿", uri, "去哪儿旅行", if (query.isNotEmpty()) "去哪儿直搜：$query" else "打开去哪儿")
            }
            low.contains("同程") || low == "tongcheng" -> {
                val uri = if (query.isNotEmpty()) "tcwireless://search?keyword=$q" else "tcwireless://"
                ResolvedDeepLink("同程旅行", uri, "同程旅行", if (query.isNotEmpty()) "同程直搜：$query" else "打开同程旅行")
            }
            low.contains("飞猪") || low == "fliggy" -> {
                val uri = if (query.isNotEmpty()) "fliggy://search?keyword=$q" else "fliggy://"
                ResolvedDeepLink("飞猪", uri, "飞猪旅行", if (query.isNotEmpty()) "飞猪直搜：$query" else "打开飞猪")
            }
            low.contains("12306") || low.contains("铁路") -> {
                ResolvedDeepLink("铁路12306", "ticket://", "铁路12306", "打开铁路12306")
            }

            // ==========================================
            // 2. FINANCE, PAYMENTS & BANKING
            // ==========================================
            low.contains("支付宝") || low == "alipay" -> {
                val (appId, label) = when {
                    query.contains("积分") || query.contains("会员") || query.contains("签到") -> "20000160" to "支付宝会员·领积分"
                    query.contains("扫") -> "10000007" to "支付宝扫一扫"
                    query.contains("乘车") || query.contains("公交") || query.contains("地铁") -> "200011235" to "支付宝乘车码"
                    query.contains("付款") || query.contains("收款") || query.contains("收付款") || query.contains("付钱") -> "20000056" to "支付宝付款码"
                    query.contains("转账") -> "20000116" to "支付宝转账"
                    query.contains("账单") -> "20000003" to "支付宝账单"
                    query.contains("蚂蚁森林") || query.contains("森林") -> "60000002" to "蚂蚁森林"
                    query.contains("蚂蚁庄园") || query.contains("庄园") -> "66666674" to "蚂蚁庄园"
                    query.contains("芭芭农场") || query.contains("农场") -> "68687599" to "芭芭农场"
                    query.contains("余额宝") -> "20000032" to "支付宝余额宝"
                    query.contains("滴滴") -> "20000754" to "支付宝滴滴出行"
                    query.contains("快递") -> "20000778" to "我的快递"
                    else -> "20000001" to "打开支付宝"
                }
                ResolvedDeepLink("支付宝", "alipays://platformapi/startapp?appId=$appId", "支付宝", label)
            }
            low.contains("云闪付") || low == "unionpay" -> {
                val uri = when {
                    query.contains("扫") -> "upwallet://scan"
                    query.contains("乘车") || query.contains("公交") || query.contains("地铁") -> "upwallet://paycode"
                    query.contains("付款") || query.contains("收款") || query.contains("付") -> "upwallet://paycode"
                    else -> "upwallet://"
                }
                ResolvedDeepLink("云闪付", uri, "云闪付", if (query.isNotEmpty()) "云闪付：$query" else "打开云闪付")
            }
            low.contains("招商银行") || low.contains("招行") -> {
                ResolvedDeepLink("招商银行", "cmbmobilebank://", "招商银行", "打开招商银行")
            }
            low.contains("工商银行") || low.contains("工行") -> {
                ResolvedDeepLink("中国工商银行", "icbc://", "中国工商银行", "打开中国工商银行")
            }
            low.contains("建设银行") || low.contains("建行") -> {
                ResolvedDeepLink("中国建设银行", "ccb://", "中国建设银行", "打开中国建设银行")
            }
            low.contains("农业银行") || low.contains("农行") -> {
                ResolvedDeepLink("中国农业银行", "bankabc://", "中国农业银行", "打开中国农业银行")
            }
            low.contains("中国银行") || low.contains("中行") -> {
                ResolvedDeepLink("中国银行", "boc://", "中国银行", "打开中国银行")
            }
            low.contains("交通银行") || low.contains("交行") -> {
                ResolvedDeepLink("交通银行", "bankcomm://", "交通银行", "打开交通银行")
            }
            low.contains("平安银行") || low.contains("口袋银行") -> {
                ResolvedDeepLink("平安口袋银行", "pingan://", "平安口袋银行", "打开平安口袋银行")
            }
            low.contains("京东金融") -> {
                ResolvedDeepLink("京东金融", "jdmobile://", "京东金融", "打开京东金融")
            }

            // ==========================================
            // 3. E-COMMERCE & RETAIL
            // ==========================================
            low.contains("淘宝") || low == "taobao" -> {
                val uri = when {
                    query.contains("购物车") || low.contains("购物车") -> "taobao://cart"
                    query.contains("订单") || low.contains("订单") -> "taobao://my_orders"
                    query.contains("扫") || low.contains("扫") -> "taobao://scan"
                    query.isNotEmpty() -> "taobao://s.m.taobao.com/h5?q=$q"
                    else -> "taobao://m.taobao.com"
                }
                ResolvedDeepLink("淘宝", uri, "淘宝", if (query.isNotEmpty()) "淘宝直达：$query" else "打开淘宝")
            }
            low.contains("天猫") || low == "tmall" -> {
                val uri = if (query.isNotEmpty()) "tmall://page.tm/search?q=$q" else "tmall://page.tm/home"
                ResolvedDeepLink("天猫", uri, "手机天猫", if (query.isNotEmpty()) "天猫直搜：$query" else "打开天猫")
            }
            low.contains("京东到家") -> {
                val uri = if (query.isNotEmpty()) "daojia://search?keyword=$q" else "daojia://"
                ResolvedDeepLink("京东到家", uri, "京东到家", if (query.isNotEmpty()) "京东到家直搜：$query" else "打开京东到家")
            }
            low.contains("京东") || low == "jd" -> {
                val uri = when {
                    query.contains("购物车") || low.contains("购物车") ->
                        "openapp.jdmobile://virtual?params=${enc("""{"category":"jump","des":"cart"}""")}"
                    query.contains("订单") || low.contains("订单") ->
                        "openapp.jdmobile://virtual?params=${enc("""{"category":"jump","des":"orderList"}""")}"
                    query.isNotEmpty() ->
                        "openapp.jdmobile://virtual?params=${enc("""{"category":"jump","des":"productList","keyWord":"${escJson(query)}","from":"search"}""")}"
                    else -> "openapp.jdmobile://virtual"
                }
                ResolvedDeepLink("京东", uri, "京东", if (query.isNotEmpty()) "京东直达：$query" else "打开京东")
            }
            low.contains("拼多多") || low == "pdd" -> {
                val uri = when {
                    query.contains("订单") || low.contains("订单") -> "pinduoduo://com.xunmeng.pinduoduo/orders.html"
                    query.isNotEmpty() -> "pinduoduo://com.xunmeng.pinduoduo/search_result.html?search_key=$q"
                    else -> "pinduoduo://com.xunmeng.pinduoduo/"
                }
                ResolvedDeepLink("拼多多", uri, "拼多多", if (query.isNotEmpty()) "拼多多直达：$query" else "打开拼多多")
            }
            low.contains("唯品会") || low == "vipshop" -> {
                val uri = if (query.isNotEmpty()) "vipshop://search?keyword=$q" else "vipshop://home"
                ResolvedDeepLink("唯品会", uri, "唯品会", if (query.isNotEmpty()) "唯品会直搜：$query" else "打开唯品会")
            }
            low.contains("闲鱼") || low == "xianyu" || low == "idlefish" -> {
                val uri = when {
                    query.contains("订单") || query.contains("买到") -> "fleamarket://my_bought"
                    query.isNotEmpty() -> "fleamarket://search?keyword=$q"
                    else -> "fleamarket://home"
                }
                ResolvedDeepLink("闲鱼", uri, "闲鱼", if (query.isNotEmpty()) "闲鱼直搜：$query" else "打开闲鱼")
            }
            low.contains("转转") || low == "zhuanzhuan" -> {
                val uri = if (query.isNotEmpty()) "zhuanzhuan://search?keyword=$q" else "zhuanzhuan://home"
                ResolvedDeepLink("转转", uri, "转转", if (query.isNotEmpty()) "转转直搜：$query" else "打开转转")
            }
            low.contains("得物") || low == "dewu" || low == "duapp" || low == "毒" -> {
                val uri = if (query.isNotEmpty()) "duapp://search?keyword=$q" else "duapp://home"
                ResolvedDeepLink("得物", uri, "得物", if (query.isNotEmpty()) "得物直搜：$query" else "打开得物")
            }
            low.contains("1688") || low.contains("阿里巴巴") -> {
                val uri = if (query.isNotEmpty()) "wireless1688://search?keywords=$q" else "wireless1688://"
                ResolvedDeepLink("1688", uri, "1688", if (query.isNotEmpty()) "1688直搜：$query" else "打开1688")
            }
            low.contains("淘特") || low.contains("淘宝特价") -> {
                val uri = if (query.isNotEmpty()) "litetao://search?keyword=$q" else "litetao://"
                ResolvedDeepLink("淘特", uri, "淘特", if (query.isNotEmpty()) "淘特直搜：$query" else "打开淘特")
            }
            low.contains("苏宁") || low == "suning" -> {
                val uri = if (query.isNotEmpty()) "suning://search?keyword=$q" else "suning://"
                ResolvedDeepLink("苏宁易购", uri, "苏宁易购", if (query.isNotEmpty()) "苏宁直搜：$query" else "打开苏宁易购")
            }

            // ==========================================
            // 4. LOCAL LIFE, FOOD & GROCERY
            // ==========================================
            low.contains("美团外卖") -> {
                val uri = if (query.isNotEmpty()) "meituanwaimai://waimai.meituan.com/search?query=$q" else "meituanwaimai://waimai.meituan.com/home"
                ResolvedDeepLink("美团外卖", uri, "美团外卖", if (query.isNotEmpty()) "美团外卖直搜：$query" else "打开美团外卖")
            }
            low.contains("美团") || low == "meituan" -> {
                val uri = when {
                    query.contains("订单") || low.contains("订单") -> "imeituan://www.meituan.com/my/orders"
                    query.isNotEmpty() -> "imeituan://www.meituan.com/search?q=$q"
                    else -> "imeituan://www.meituan.com/home"
                }
                ResolvedDeepLink("美团", uri, "美团", if (query.isNotEmpty()) "美团直达：$query" else "打开美团")
            }
            low.contains("饿了么") || low == "eleme" -> {
                val uri = when {
                    query.contains("订单") || low.contains("订单") -> "eleme://orders"
                    query.isNotEmpty() -> "eleme://search?keyword=$q"
                    else -> "eleme://home"
                }
                ResolvedDeepLink("饿了么", uri, "饿了么", if (query.isNotEmpty()) "饿了么直达：$query" else "打开饿了么")
            }
            low.contains("大众点评") || low == "dianping" -> {
                val uri = if (query.isNotEmpty()) "dianping://searchshoplist?keyword=$q" else "dianping://home"
                ResolvedDeepLink("大众点评", uri, "大众点评", if (query.isNotEmpty()) "大众点评直搜：$query" else "打开大众点评")
            }
            low.contains("盒马") || low == "fresh" || low == "hema" -> {
                val uri = if (query.isNotEmpty()) "hema://search?keyword=$q" else "hema://home"
                ResolvedDeepLink("盒马", uri, "盒马鲜生", if (query.isNotEmpty()) "盒马直搜：$query" else "打开盒马")
            }
            low.contains("叮咚买菜") || low == "dingdong" -> {
                val uri = if (query.isNotEmpty()) "dingdong://search?keyword=$q" else "dingdong://"
                ResolvedDeepLink("叮咚买菜", uri, "叮咚买菜", if (query.isNotEmpty()) "叮咚直搜：$query" else "打开叮咚买菜")
            }
            low.contains("朴朴") || low == "pupu" -> {
                val uri = if (query.isNotEmpty()) "pupu://search?keyword=$q" else "pupu://"
                ResolvedDeepLink("朴朴超市", uri, "朴朴超市", if (query.isNotEmpty()) "朴朴直搜：$query" else "打开朴朴超市")
            }
            low.contains("山姆") || low == "samsclub" -> {
                val uri = if (query.isNotEmpty()) "samsclub://search?keyword=$q" else "samsclub://"
                ResolvedDeepLink("山姆会员商店", uri, "山姆会员商店", if (query.isNotEmpty()) "山姆直搜：$query" else "打开山姆会员商店")
            }
            low.contains("肯德基") || low == "kfc" -> {
                ResolvedDeepLink("肯德基", "kfc://", "肯德基", "打开肯德基")
            }
            low.contains("麦当劳") || low == "mcdonalds" -> {
                ResolvedDeepLink("麦当劳", "mcdonalds://", "麦当劳", "打开麦当劳")
            }
            low.contains("瑞幸") || low == "luckin" -> {
                ResolvedDeepLink("瑞幸咖啡", "luckincoffee://", "瑞幸咖啡", "打开瑞幸咖啡")
            }
            low.contains("星巴克") || low == "starbucks" -> {
                ResolvedDeepLink("星巴克", "starbucks://", "星巴克", "打开星巴克")
            }

            // ==========================================
            // 5. VIDEO, SHORT VIDEO & LIVESTREAM
            // ==========================================
            low.contains("b站") || low.contains("哔哩") || low == "bilibili" -> {
                val uri = when {
                    query.contains("动态") -> "bilibili://main/dynamic"
                    query.contains("直播") -> "bilibili://live/home"
                    query.isNotEmpty() -> "bilibili://search?keyword=$q"
                    else -> "bilibili://main/home"
                }
                ResolvedDeepLink("哔哩哔哩", uri, "哔哩哔哩", if (query.isNotEmpty()) "B站直达：$query" else "打开哔哩哔哩")
            }
            low.contains("抖音极速版") -> {
                val uri = if (query.isNotEmpty()) "snssdk2329://search/result?keyword=$q" else "snssdk2329://feed"
                ResolvedDeepLink("抖音极速版", uri, "抖音极速版", if (query.isNotEmpty()) "抖音极速版直搜：$query" else "打开抖音极速版")
            }
            low.contains("抖音") || low == "douyin" -> {
                val uri = when {
                    query.contains("热搜") || low.contains("热搜") || query.contains("榜") -> "snssdk1128://hotsearch"
                    query.contains("拍摄") || query.contains("拍视频") -> "snssdk1128://record"
                    query.isNotEmpty() -> "snssdk1128://search/result?keyword=$q"
                    else -> "snssdk1128://feed"
                }
                ResolvedDeepLink("抖音", uri, "抖音", if (query.isNotEmpty()) "抖音直达：$query" else "打开抖音")
            }
            low.contains("快手极速版") -> {
                val uri = if (query.isNotEmpty()) "ksnebula://search?keyword=$q" else "ksnebula://home"
                ResolvedDeepLink("快手极速版", uri, "快手极速版", if (query.isNotEmpty()) "快手极速版直搜：$query" else "打开快手极速版")
            }
            low.contains("快手") || low == "kuaishou" || low == "kwai" -> {
                val uri = when {
                    query.contains("拍摄") || query.contains("拍视频") -> "kwai://record"
                    query.isNotEmpty() -> "kwai://search?keyword=$q"
                    else -> "kwai://home"
                }
                ResolvedDeepLink("快手", uri, "快手", if (query.isNotEmpty()) "快手直达：$query" else "打开快手")
            }
            low.contains("小红书") || low == "xhs" -> {
                val uri = if (query.isNotEmpty()) "xhsdiscover://search/result?keyword=$q" else "xhsdiscover://home"
                ResolvedDeepLink("小红书", uri, "小红书", if (query.isNotEmpty()) "小红书直搜：$query" else "打开小红书")
            }
            low.contains("爱奇艺") || low == "iqiyi" -> {
                val uri = if (query.isNotEmpty()) "iqiyi://mobile/search?key=$q" else "iqiyi://mobile/home"
                ResolvedDeepLink("爱奇艺", uri, "爱奇艺", if (query.isNotEmpty()) "爱奇艺直搜：$query" else "打开爱奇艺")
            }
            low.contains("腾讯视频") || low == "vqq" -> {
                val uri = if (query.isNotEmpty()) "tenvideo2://?action=7&search_key=$q" else "tenvideo2://"
                ResolvedDeepLink("腾讯视频", uri, "腾讯视频", if (query.isNotEmpty()) "腾讯视频直搜：$query" else "打开腾讯视频")
            }
            low.contains("优酷") || low == "youku" -> {
                val uri = if (query.isNotEmpty()) "youku://search?keyword=$q" else "youku://home"
                ResolvedDeepLink("优酷", uri, "优酷视频", if (query.isNotEmpty()) "优酷直搜：$query" else "打开优酷")
            }
            low.contains("芒果") || low == "mgtv" -> {
                val uri = if (query.isNotEmpty()) "imgotv://search?keyword=$q" else "imgotv://"
                ResolvedDeepLink("芒果TV", uri, "芒果TV", if (query.isNotEmpty()) "芒果TV直搜：$query" else "打开芒果TV")
            }
            low.contains("西瓜视频") || low == "xigua" -> {
                val uri = if (query.isNotEmpty()) "snssdk32://search?keyword=$q" else "snssdk32://"
                ResolvedDeepLink("西瓜视频", uri, "西瓜视频", if (query.isNotEmpty()) "西瓜视频直搜：$query" else "打开西瓜视频")
            }
            low.contains("斗鱼") || low == "douyu" -> {
                val uri = if (query.isNotEmpty()) "douyu://search?keyword=$q" else "douyu://"
                ResolvedDeepLink("斗鱼", uri, "斗鱼", if (query.isNotEmpty()) "斗鱼直搜：$query" else "打开斗鱼")
            }
            low.contains("虎牙") || low == "huya" -> {
                val uri = if (query.isNotEmpty()) "huya://search?keyword=$q" else "huya://"
                ResolvedDeepLink("虎牙直播", uri, "虎牙直播", if (query.isNotEmpty()) "虎牙直搜：$query" else "打开虎牙")
            }
            low.contains("youtube") -> {
                val uri = if (query.isNotEmpty()) "https://www.youtube.com/results?search_query=$q" else "https://www.youtube.com"
                ResolvedDeepLink("YouTube", uri, "YouTube", if (query.isNotEmpty()) "YouTube直搜：$query" else "打开YouTube")
            }

            // ==========================================
            // 6. MUSIC, AUDIO & READING
            // ==========================================
            low.contains("网易云") || low == "cloudmusic" -> {
                val uri = when {
                    query.contains("推荐") || low.contains("推荐") -> "orpheus://daily_recommend"
                    query.contains("我喜欢") || query.contains("红心") -> "orpheus://my_like"
                    query.isNotEmpty() -> "orpheus://search?keyword=$q"
                    else -> "orpheus://home"
                }
                ResolvedDeepLink("网易云音乐", uri, "网易云音乐", if (query.isNotEmpty()) "网易云直达：$query" else "打开网易云音乐")
            }
            low.contains("qq音乐") || low == "qqmusic" -> {
                val uri = if (query.isNotEmpty()) {
                    "qqmusic://qq.com/ui/openUrl?p=${enc("""{"url":"https://y.qq.com/n/ryqq/search?w=$q"}""")}"
                } else {
                    "qqmusic://qq.com/ui/openUrl"
                }
                ResolvedDeepLink("QQ音乐", uri, "QQ音乐", if (query.isNotEmpty()) "QQ音乐直搜：$query" else "打开QQ音乐")
            }
            low.contains("酷狗") || low == "kugou" -> {
                val uri = if (query.isNotEmpty()) "kugouURL://start.search?keyword=$q" else "kugouURL://"
                ResolvedDeepLink("酷狗音乐", uri, "酷狗音乐", if (query.isNotEmpty()) "酷狗直搜：$query" else "打开酷狗音乐")
            }
            low.contains("酷我") || low == "kuwo" -> {
                val uri = if (query.isNotEmpty()) "kuwoplayer://search?key=$q" else "kuwoplayer://"
                ResolvedDeepLink("酷我音乐", uri, "酷我音乐", if (query.isNotEmpty()) "酷我直搜：$query" else "打开酷我音乐")
            }
            low.contains("咪咕音乐") || low == "migumusic" -> {
                val uri = if (query.isNotEmpty()) "migumusic://search?keyword=$q" else "migumusic://"
                ResolvedDeepLink("咪咕音乐", uri, "咪咕音乐", if (query.isNotEmpty()) "咪咕直搜：$query" else "打开咪咕音乐")
            }
            low.contains("喜马拉雅") || low == "ximalaya" -> {
                val uri = if (query.isNotEmpty()) "iting://open?msg_type=98&search_key=$q" else "iting://"
                ResolvedDeepLink("喜马拉雅", uri, "喜马拉雅", if (query.isNotEmpty()) "喜马拉雅直搜：$query" else "打开喜马拉雅")
            }
            low.contains("微信读书") || low == "weread" -> {
                val uri = if (query.isNotEmpty()) "weread://search?keyword=$q" else "weread://"
                ResolvedDeepLink("微信读书", uri, "微信读书", if (query.isNotEmpty()) "微信读书直搜：$query" else "打开微信读书")
            }
            low.contains("番茄小说") || low.contains("番茄免费小说") -> {
                val uri = if (query.isNotEmpty()) "dragonread://search?keyword=$q" else "dragonread://"
                ResolvedDeepLink("番茄免费小说", uri, "番茄免费小说", if (query.isNotEmpty()) "番茄小说直搜：$query" else "打开番茄免费小说")
            }
            low.contains("七猫") -> {
                val uri = if (query.isNotEmpty()) "qimao://search?keyword=$q" else "qimao://"
                ResolvedDeepLink("七猫免费小说", uri, "七猫免费小说", if (query.isNotEmpty()) "七猫直搜：$query" else "打开七猫免费小说")
            }
            low.contains("蜻蜓") -> {
                ResolvedDeepLink("蜻蜓FM", "qingting://", "蜻蜓FM", "打开蜻蜓FM")
            }
            low.contains("得到") -> {
                ResolvedDeepLink("得到", "luojilab://", "得到", "打开得到")
            }

            // ==========================================
            // 7. SOCIAL, CONTENT & SEARCH
            // ==========================================
            low.contains("微信") || low == "wechat" -> {
                val uri = when {
                    query.contains("扫") || low.contains("扫") -> "weixin://scanqrcode"
                    else -> "weixin://"
                }
                ResolvedDeepLink("微信", uri, "微信", if (query.contains("扫")) "微信扫一扫" else "直达微信")
            }
            low.contains("qq") && !low.contains("音乐") && !low.contains("地图") -> {
                ResolvedDeepLink("QQ", "mqq://", "QQ", "打开QQ")
            }
            low.contains("微博") || low == "weibo" -> {
                val uri = when {
                    query.contains("热搜") || low.contains("热搜") || query.contains("榜") -> "sinaweibo://hotsearch"
                    query.isNotEmpty() -> "sinaweibo://searchall?q=$q"
                    else -> "sinaweibo://gotohome"
                }
                ResolvedDeepLink("微博", uri, "微博", if (query.isNotEmpty()) "微博直达：$query" else "打开微博")
            }
            low.contains("知乎") || low == "zhihu" -> {
                val uri = if (query.isNotEmpty()) "zhihu://search?q=$q" else "zhihu://feed"
                ResolvedDeepLink("知乎", uri, "知乎", if (query.isNotEmpty()) "知乎直搜：$query" else "打开知乎")
            }
            low.contains("贴吧") || low == "tieba" -> {
                val uri = if (query.isNotEmpty()) "tbclient://search?word=$q" else "tbclient://"
                ResolvedDeepLink("百度贴吧", uri, "百度贴吧", if (query.isNotEmpty()) "贴吧直搜：$query" else "打开百度贴吧")
            }
            low.contains("豆瓣") || low == "douban" -> {
                val uri = if (query.isNotEmpty()) "douban://douban.com/search?q=$q" else "douban://"
                ResolvedDeepLink("豆瓣", uri, "豆瓣", if (query.isNotEmpty()) "豆瓣直搜：$query" else "打开豆瓣")
            }
            low.contains("脉脉") || low == "maimai" -> {
                val uri = if (query.isNotEmpty()) "taou.maimai://search?keyword=$q" else "taou.maimai://"
                ResolvedDeepLink("脉脉", uri, "脉脉", if (query.isNotEmpty()) "脉脉直搜：$query" else "打开脉脉")
            }
            low.contains("今日头条") || low == "toutiao" -> {
                val uri = if (query.isNotEmpty()) "snssdk141://search?keyword=$q" else "snssdk141://"
                ResolvedDeepLink("今日头条", uri, "今日头条", if (query.isNotEmpty()) "今日头条直搜：$query" else "打开今日头条")
            }
            low == "百度" || low == "baidu" || low.contains("手机百度") -> {
                val uri = if (query.isNotEmpty()) {
                    "baiduboxapp://v1/easybrowse/open?url=${enc("https://www.baidu.com/s?wd=$q")}"
                } else {
                    "baiduboxapp://"
                }
                ResolvedDeepLink("百度", uri, "百度", if (query.isNotEmpty()) "百度直搜：$query" else "打开百度")
            }
            low.contains("夸克") || low == "quark" -> {
                val uri = if (query.isNotEmpty()) "quark://search?q=$q" else "quark://"
                ResolvedDeepLink("夸克", uri, "夸克", if (query.isNotEmpty()) "夸克直搜：$query" else "打开夸克")
            }
            low.contains("uc") -> {
                val uri = if (query.isNotEmpty()) "ucbrowser://search?keyword=$q" else "ucbrowser://"
                ResolvedDeepLink("UC浏览器", uri, "UC浏览器", if (query.isNotEmpty()) "UC直搜：$query" else "打开UC浏览器")
            }

            // ==========================================
            // 8. REAL ESTATE & AUTOMOTIVE
            // ==========================================
            low.contains("汽车之家") || low == "autohome" -> {
                val uri = if (query.isNotEmpty()) "autohome://search?q=$q" else "autohome://"
                ResolvedDeepLink("汽车之家", uri, "汽车之家", if (query.isNotEmpty()) "汽车之家直搜：$query" else "打开汽车之家")
            }
            low.contains("懂车帝") || low == "dongchedi" -> {
                val uri = if (query.isNotEmpty()) "snssdk36://search?keyword=$q" else "snssdk36://"
                ResolvedDeepLink("懂车帝", uri, "懂车帝", if (query.isNotEmpty()) "懂车帝直搜：$query" else "打开懂车帝")
            }
            low.contains("易车") || low == "yiche" -> {
                val uri = if (query.isNotEmpty()) "yicheapp://search?keyword=$q" else "yicheapp://"
                ResolvedDeepLink("易车", uri, "易车", if (query.isNotEmpty()) "易车直搜：$query" else "打开易车")
            }
            low.contains("贝壳") || low == "beike" -> {
                val uri = if (query.isNotEmpty()) "bk://search?keyword=$q" else "bk://"
                ResolvedDeepLink("贝壳找房", uri, "贝壳找房", if (query.isNotEmpty()) "贝壳直搜：$query" else "打开贝壳找房")
            }
            low.contains("链家") || low == "lianjia" -> {
                val uri = if (query.isNotEmpty()) "lianjia://search?keyword=$q" else "lianjia://"
                ResolvedDeepLink("链家", uri, "链家", if (query.isNotEmpty()) "链家直搜：$query" else "打开链家")
            }
            low.contains("安居客") || low == "anjuke" -> {
                val uri = if (query.isNotEmpty()) "anjuke://search?keyword=$q" else "anjuke://"
                ResolvedDeepLink("安居客", uri, "安居客", if (query.isNotEmpty()) "安居客直搜：$query" else "打开安居客")
            }

            // ==========================================
            // 9. TOOLS, PRODUCTIVITY & CLOUD
            // ==========================================
            low.contains("有道词典") || low == "youdao" -> {
                val uri = if (query.isNotEmpty()) "yddictproapp://search?keyword=$q" else "yddictproapp://"
                ResolvedDeepLink("网易有道词典", uri, "网易有道词典", if (query.isNotEmpty()) "有道词典直搜：$query" else "打开有道词典")
            }
            low.contains("wps") -> {
                ResolvedDeepLink("WPS Office", "wps://", "WPS Office", "打开WPS Office")
            }
            low.contains("百度网盘") -> {
                ResolvedDeepLink("百度网盘", "baidunetdisk://", "百度网盘", "打开百度网盘")
            }
            low.contains("阿里云盘") -> {
                ResolvedDeepLink("阿里云盘", "smartdrive://", "阿里云盘", "打开阿里云盘")
            }
            low.contains("腾讯会议") || low == "wemeet" -> {
                ResolvedDeepLink("腾讯会议", "wemeet://", "腾讯会议", "打开腾讯会议")
            }
            low.contains("boss直聘") || low == "bosszp" -> {
                val uri = if (query.isNotEmpty()) "bosszp://bosszhipin.app/search?query=$q" else "bosszp://"
                ResolvedDeepLink("BOSS直聘", uri, "BOSS直聘", if (query.isNotEmpty()) "BOSS直聘直搜：$query" else "打开BOSS直聘")
            }
            low.contains("菜鸟") || low == "cainiao" -> {
                ResolvedDeepLink("菜鸟", "cainiao://", "菜鸟", "打开菜鸟")
            }
            low.contains("顺丰") || low == "sfexpress" -> {
                ResolvedDeepLink("顺丰速运", "sfexpress://", "顺丰速运", "打开顺丰速运")
            }
            low.contains("汽水音乐") -> {
                val uri = if (query.isNotEmpty()) "luna://search?keyword=$q" else "luna://"
                ResolvedDeepLink("汽水音乐", uri, "汽水音乐", if (query.isNotEmpty()) "汽水音乐直搜：$query" else "打开汽水音乐")
            }
            low.contains("马蜂窝") -> {
                val uri = if (query.isNotEmpty()) "mafengwo://search?keyword=$q" else "mafengwo://"
                ResolvedDeepLink("马蜂窝", uri, "马蜂窝", if (query.isNotEmpty()) "马蜂窝直搜：$query" else "打开马蜂窝")
            }
            low.contains("华住会") -> {
                ResolvedDeepLink("华住会", "htinns://", "华住会", "打开华住会")
            }
            low.contains("大麦") -> {
                val uri = if (query.isNotEmpty()) "damai://search?keyword=$q" else "damai://"
                ResolvedDeepLink("大麦", uri, "大麦", if (query.isNotEmpty()) "大麦直搜：$query" else "打开大麦")
            }
            low.contains("猫眼") -> {
                val uri = if (query.isNotEmpty()) "meituanmovie://www.meituan.com/search?kw=$q" else "meituanmovie://"
                ResolvedDeepLink("猫眼", uri, "猫眼", if (query.isNotEmpty()) "猫眼直搜：$query" else "打开猫眼")
            }
            low.contains("淘票票") -> {
                val uri = if (query.isNotEmpty()) "taopiaopiao://search?keyword=$q" else "taopiaopiao://"
                ResolvedDeepLink("淘票票", uri, "淘票票", if (query.isNotEmpty()) "淘票票直搜：$query" else "打开淘票票")
            }
            low.contains("起点") -> {
                val uri = if (query.isNotEmpty()) "QDReader://search?keyword=$q" else "QDReader://"
                ResolvedDeepLink("起点读书", uri, "起点读书", if (query.isNotEmpty()) "起点读书直搜：$query" else "打开起点读书")
            }
            low == "taptap" -> {
                val uri = if (query.isNotEmpty()) "taptap://taptap.com/search?kw=$q" else "taptap://"
                ResolvedDeepLink("TapTap", uri, "TapTap", if (query.isNotEmpty()) "TapTap直搜：$query" else "打开TapTap")
            }
            low.contains("酷安") || low == "coolapk" -> {
                val uri = if (query.isNotEmpty()) "coolmarket://search?q=$q" else "coolmarket://"
                ResolvedDeepLink("酷安", uri, "酷安", if (query.isNotEmpty()) "酷安直搜：$query" else "打开酷安")
            }
            low == "tiktok" -> {
                val uri = if (query.isNotEmpty()) "https://www.tiktok.com/search?q=$q" else "https://www.tiktok.com"
                ResolvedDeepLink("TikTok", uri, "TikTok", if (query.isNotEmpty()) "TikTok直搜：$query" else "打开TikTok")
            }
            low == "chrome" || low.contains("谷歌浏览器") || low == "浏览器" -> {
                val uri = if (query.isNotEmpty()) "https://www.baidu.com/s?wd=$q" else "https://www.baidu.com"
                ResolvedDeepLink("Chrome", uri, "Chrome", if (query.isNotEmpty()) "浏览器直搜：$query" else "打开Chrome")
            }

            // ==========================================
            // 10. GLOBAL MAINSTREAM APPS
            // ==========================================
            low == "google maps" || low == "gmaps" || low.contains("谷歌地图") -> {
                val wantsRoute = query.contains("导航") || query.contains("路线") || query.contains("怎么走") ||
                    query.contains("directions", ignoreCase = true) || low.contains("导航")
                val cleanDest = query.replace(Regex("^(?:导航去|导航到|路线到|directions\\s+to)\\s*", RegexOption.IGNORE_CASE), "").trim()
                val eq = enc(cleanDest.ifEmpty { query })
                val uri = when {
                    cleanDest.isNotEmpty() && wantsRoute -> "google.navigation:q=$eq"
                    query.isNotEmpty() -> "https://www.google.com/maps/search/?api=1&query=$q"
                    else -> "https://maps.google.com"
                }
                ResolvedDeepLink("Google Maps", uri, "Google Maps", if (query.isNotEmpty()) "Google Maps：$query" else "打开 Google Maps")
            }
            low == "spotify" || low.contains("声破天") -> {
                val uri = if (query.isNotEmpty()) "spotify://search/$q" else "spotify://"
                ResolvedDeepLink("Spotify", uri, "Spotify", if (query.isNotEmpty()) "Spotify直搜：$query" else "打开Spotify")
            }
            low == "telegram" || low == "tg" || low == "电报" -> {
                ResolvedDeepLink("Telegram", "tg://", "Telegram", "打开Telegram")
            }
            low == "whatsapp" -> {
                ResolvedDeepLink("WhatsApp", "whatsapp://", "WhatsApp", "打开WhatsApp")
            }
            low == "twitter" || low == "推特" -> {
                val uri = if (query.isNotEmpty()) "twitter://search?query=$q" else "twitter://timeline"
                ResolvedDeepLink("X (Twitter)", uri, "Twitter", if (query.isNotEmpty()) "Twitter直搜：$query" else "打开Twitter")
            }
            low == "instagram" || low == "ins" -> {
                ResolvedDeepLink("Instagram", "instagram://app", "Instagram", "打开Instagram")
            }
            low == "reddit" -> {
                val uri = if (query.isNotEmpty()) "https://www.reddit.com/search/?q=$q" else "reddit://"
                ResolvedDeepLink("Reddit", uri, "Reddit", if (query.isNotEmpty()) "Reddit直搜：$query" else "打开Reddit")
            }
            low == "github" -> {
                val uri = if (query.isNotEmpty()) "https://github.com/search?q=$q" else "https://github.com"
                ResolvedDeepLink("GitHub", uri, "GitHub", if (query.isNotEmpty()) "GitHub直搜：$query" else "打开GitHub")
            }
            low == "netflix" || low == "奈飞" || low == "网飞" -> {
                val uri = if (query.isNotEmpty()) "nflx://www.netflix.com/search?q=$q" else "nflx://www.netflix.com"
                ResolvedDeepLink("Netflix", uri, "Netflix", if (query.isNotEmpty()) "Netflix直搜：$query" else "打开Netflix")
            }
            low == "amazon" || low == "亚马逊" -> {
                val uri = if (query.isNotEmpty()) "https://www.amazon.com/s?k=$q" else "https://www.amazon.com"
                ResolvedDeepLink("Amazon", uri, "Amazon", if (query.isNotEmpty()) "Amazon直搜：$query" else "打开Amazon")
            }
            low == "gmail" || low == "谷歌邮箱" -> {
                ResolvedDeepLink("Gmail", "googlegmail://", "Gmail", "打开Gmail")
            }
            low == "google play" || low == "play store" || low == "play商店" || low == "谷歌商店" -> {
                val uri = if (query.isNotEmpty()) "market://search?q=$q" else "https://play.google.com/store"
                ResolvedDeepLink("Google Play", uri, "Google Play", if (query.isNotEmpty()) "Google Play直搜：$query" else "打开Google Play")
            }
            low == "ebay" -> {
                val uri = if (query.isNotEmpty()) "https://www.ebay.com/sch/i.html?_nkw=$q" else "ebay://"
                ResolvedDeepLink("eBay", uri, "eBay", if (query.isNotEmpty()) "eBay Search: $query" else "Open eBay")
            }
            low == "walmart" -> {
                val uri = if (query.isNotEmpty()) "https://www.walmart.com/search?q=$q" else "walmart://"
                ResolvedDeepLink("Walmart", uri, "Walmart", if (query.isNotEmpty()) "Walmart Search: $query" else "Open Walmart")
            }
            low == "airbnb" || low == "爱彼迎" -> {
                val uri = if (query.isNotEmpty()) "https://www.airbnb.com/s/$q/homes" else "airbnb://"
                ResolvedDeepLink("Airbnb", uri, "Airbnb", if (query.isNotEmpty()) "Airbnb: $query" else "Open Airbnb")
            }
            low == "booking.com" || low == "booking" -> {
                val uri = if (query.isNotEmpty()) "https://www.booking.com/searchresults.html?ss=$q" else "booking://"
                ResolvedDeepLink("Booking.com", uri, "Booking.com", if (query.isNotEmpty()) "Booking: $query" else "Open Booking.com")
            }
            low == "doordash" -> {
                val uri = if (query.isNotEmpty()) "https://www.doordash.com/search/store/$q/" else "doordash://"
                ResolvedDeepLink("DoorDash", uri, "DoorDash", if (query.isNotEmpty()) "DoorDash: $query" else "Open DoorDash")
            }
            low == "linkedin" || low == "领英" -> {
                val uri = if (query.isNotEmpty()) "https://www.linkedin.com/search/results/all/?keywords=$q" else "linkedin://"
                ResolvedDeepLink("LinkedIn", uri, "LinkedIn", if (query.isNotEmpty()) "LinkedIn: $query" else "Open LinkedIn")
            }
            low == "mercari" || low == "メルカリ" -> {
                val uri = if (query.isNotEmpty()) "mercari://search?keyword=$q" else "mercari://"
                ResolvedDeepLink("Mercari", uri, "Mercari", if (query.isNotEmpty()) "Mercari: $query" else "Open Mercari")
            }
            low == "rakuten" || low == "楽天市場" || low == "乐天" -> {
                val uri = if (query.isNotEmpty()) "https://search.rakuten.co.jp/search/mall/$q/" else "rakutenichiba://"
                ResolvedDeepLink("Rakuten", uri, "Rakuten", if (query.isNotEmpty()) "Rakuten: $query" else "Open Rakuten")
            }
            low == "naver" || low == "네이버" -> {
                val uri = if (query.isNotEmpty()) "naversearchapp://inappbrowser?url=${enc("https://m.search.naver.com/search.naver?query=$q")}" else "naversearchapp://"
                ResolvedDeepLink("Naver", uri, "Naver", if (query.isNotEmpty()) "Naver: $query" else "Open Naver")
            }
            low == "coupang" || low == "쿠팡" -> {
                val uri = if (query.isNotEmpty()) "coupang://search?q=$q" else "coupang://"
                ResolvedDeepLink("Coupang", uri, "Coupang", if (query.isNotEmpty()) "Coupang: $query" else "Open Coupang")
            }
            low == "shopee" || low == "虾皮" -> {
                val uri = if (query.isNotEmpty()) "shopee://search?keyword=$q" else "shopee://"
                ResolvedDeepLink("Shopee", uri, "Shopee", if (query.isNotEmpty()) "Shopee: $query" else "Open Shopee")
            }
            low == "lazada" -> {
                val uri = if (query.isNotEmpty()) "lazada://search?q=$q" else "lazada://"
                ResolvedDeepLink("Lazada", uri, "Lazada", if (query.isNotEmpty()) "Lazada: $query" else "Open Lazada")
            }
            low == "mercado libre" || low == "mercadolibre" -> {
                val uri = if (query.isNotEmpty()) "meli://search?q=$q" else "meli://"
                ResolvedDeepLink("Mercado Libre", uri, "Mercado Libre", if (query.isNotEmpty()) "Mercado Libre: $query" else "Open Mercado Libre")
            }
            low == "flipkart" -> {
                val uri = if (query.isNotEmpty()) "https://www.flipkart.com/search?q=$q" else "flipkart://"
                ResolvedDeepLink("Flipkart", uri, "Flipkart", if (query.isNotEmpty()) "Flipkart: $query" else "Open Flipkart")
            }
            low == "zomato" -> {
                val uri = if (query.isNotEmpty()) "zomato://search?q=$q" else "zomato://"
                ResolvedDeepLink("Zomato", uri, "Zomato", if (query.isNotEmpty()) "Zomato: $query" else "Open Zomato")
            }

            // ==========================================
            // 11. ANDROID SYSTEM SETTINGS SUBPAGES
            // ==========================================
            low in setOf("系统设置", "设置", "手机设置", "settings") || low.endsWith("设置") || low in SETTINGS_SUBPAGE_TARGETS -> {
                resolveSettingsSubpage(low, query.lowercase())
            }

            // ==========================================
            // 12. 460+ MAINSTREAM APP ATLAS DIRECT SEARCH FALLBACK
            // ==========================================
            else -> {
                if (query.isNotEmpty()) {
                    ai.sol.next.core.hyper.SolAppPlaybookAtlas.resolveDirectSearchUri(normalizedTarget, query)?.let { uri ->
                        ResolvedDeepLink(
                            appLabel = normalizedTarget,
                            uri = uri,
                            fallbackAppQuery = normalizedTarget,
                            description = "${normalizedTarget}直搜：$query",
                        )
                    }
                } else null
            }
        }
    }

    private val SETTINGS_SUBPAGE_TARGETS = setOf(
        "开发者选项", "无线调试", "关于手机", "关于本机", "关于设备", "应用管理", "应用列表",
    )

    private fun resolveSettingsSubpage(lowTarget: String, lowQuery: String): ResolvedDeepLink? {
        val combined = "$lowTarget $lowQuery".trim()
        val (action, subLabel) = when {
            combined.contains("无线调试") || combined.contains("开发者") || combined.contains("developer") ->
                "android.settings.APPLICATION_DEVELOPMENT_SETTINGS" to "开发者选项"
            combined.contains("无障碍") || combined.contains("辅助功能") || combined.contains("accessibility") ->
                "android.settings.ACCESSIBILITY_SETTINGS" to "无障碍设置"
            combined.contains("wifi") || combined.contains("wi-fi") || combined.contains("wlan") || combined.contains("无线网") ->
                "android.settings.WIFI_SETTINGS" to "WLAN 设置"
            combined.contains("蓝牙") || combined.contains("bluetooth") ->
                "android.settings.BLUETOOTH_SETTINGS" to "蓝牙设置"
            combined.contains("显示") || combined.contains("亮度") || combined.contains("深色") || combined.contains("display") ->
                "android.settings.DISPLAY_SETTINGS" to "显示设置"
            combined.contains("声音") || combined.contains("振动") || combined.contains("音量") || combined.contains("sound") ->
                "android.settings.SOUND_SETTINGS" to "声音与振动设置"
            combined.contains("电池") || combined.contains("电量") || combined.contains("省电") || combined.contains("battery") ->
                "android.intent.action.POWER_USAGE_SUMMARY" to "电池设置"
            combined.contains("存储") || combined.contains("空间") || combined.contains("storage") ->
                "android.settings.INTERNAL_STORAGE_SETTINGS" to "存储空间设置"
            combined.contains("位置") || combined.contains("定位") || combined.contains("gps") || combined.contains("location") ->
                "android.settings.LOCATION_SOURCE_SETTINGS" to "位置信息设置"
            combined.contains("nfc") ->
                "android.settings.NFC_SETTINGS" to "NFC 设置"
            combined.contains("vpn") ->
                "android.settings.VPN_SETTINGS" to "VPN 设置"
            combined.contains("语言") || combined.contains("输入法") || combined.contains("locale") || combined.contains("language") ->
                "android.settings.LOCALE_SETTINGS" to "语言设置"
            combined.contains("日期") || combined.contains("时间") || combined.contains("时区") || combined.contains("date") ->
                "android.settings.DATE_SETTINGS" to "日期和时间设置"
            combined.contains("应用") || combined.contains("apps") ->
                "android.settings.APPLICATION_SETTINGS" to "应用管理"
            combined.contains("通知") || combined.contains("notification") ->
                "android.settings.ALL_APPS_NOTIFICATION_SETTINGS" to "通知管理"
            combined.contains("关于手机") || combined.contains("关于本机") || combined.contains("关于设备") || combined.contains("about") ->
                "android.settings.DEVICE_INFO_SETTINGS" to "关于手机"
            lowTarget in setOf("系统设置", "设置", "手机设置", "settings") && lowQuery.isEmpty() ->
                "android.settings.SETTINGS" to "系统设置"
            else -> return null
        }
        return ResolvedDeepLink(
            appLabel = "系统设置",
            uri = "android-settings://$action",
            fallbackAppQuery = "系统设置",
            description = "系统设置直达：$subLabel",
        )
    }

    /**
     * Level-3 Parameterized System-0 Zero-Token Deep-Link Matcher.
     * Matches clean single-step intents like "用淘宝搜蓝牙耳机", "高德导航去虹桥火车站",
     * "打开支付宝付款码", "打开微信扫一扫", "微博热搜", "打开开发者选项" directly in < 1ms with 0 LLM tokens!
     * Strictly refuses multi-step, high-risk transfer/payment, or read/compare intents so LLM still handles complex goals.
     */
    fun matchInstantIntent(userIntent: String, includeSearch: Boolean = true): ResolvedDeepLink? {
        val clean = userIntent.trim().trimEnd('。', '！', '!', '？', '?')
        if (clean.length < 3 || clean.length > 56) return null
        if (!SolInstantIntentLauncher.permitsLocalExecution(clean) || MULTI_CLAUSE_BLOCKER.containsMatchIn(clean)) return null

        // Pattern 1: Alipay direct utilities ("打开支付宝扫一扫 / 付款码 / 乘车码 / 账单 / 蚂蚁森林 / 余额宝" — NEVER auto-trigger 转账!)
        val alipayUtil = Regex("^(?:帮我|请|打开|调出|出示)?(?:一下)?支付宝(?:的)?(扫一扫|扫码|付款码|收款码|乘车码|公交码|地铁码|账单|蚂蚁森林|余额宝|我的快递)$").find(clean)
        if (alipayUtil != null) {
            return resolve("支付宝", alipayUtil.groupValues[1])
        }

        // Pattern 2: WeChat direct utilities ("微信扫一扫 / 微信扫码")
        val wechatUtil = Regex("^(?:帮我|请|打开|调出|进入)?(?:一下)?微信(?:的)?(扫一扫|扫码)$").find(clean)
        if (wechatUtil != null) {
            return resolve("微信", "扫一扫")
        }

        // Pattern 3: UnionPay direct utilities ("云闪付扫一扫 / 付款码 / 乘车码")
        val upUtil = Regex("^(?:帮我|请|打开|调出|出示)?(?:一下)?云闪付(?:的)?(扫一扫|扫码|付款码|乘车码)$").find(clean)
        if (upUtil != null) {
            return resolve("云闪付", upUtil.groupValues[1])
        }

        // Pattern 3B: System Settings Subpages ("打开开发者选项 / 无障碍设置 / 定位设置 / NFC设置 / VPN设置 / 语言设置 / 关于手机")
        val settingsMatch = Regex(
            "^(?:帮我|请)?(?:打开|进入|跳转到?)(?:系统|手机)?(?:设置(?:里的|中的|的)?)?(开发者选项|无障碍设置|辅助功能设置|定位设置|位置信息设置|NFC设置|VPN设置|语言设置|日期和时间设置|关于手机|关于本机)(?:页面?)?$",
            RegexOption.IGNORE_CASE,
        ).find(clean)
        if (settingsMatch != null) {
            return resolve("系统设置", settingsMatch.groupValues[1])
        }

        // Pattern 4: In-App Direct Shortcuts (Cart, Orders, Hot Search, Road Traffic, Daily Music)
        val cartMatch = Regex("^(?:帮我|请|打开|进入|调出|出示|查看|看|查)?(?:一下)?(淘宝|京东)(?:的)?购物车$").find(clean)
        if (cartMatch != null) {
            return resolve(cartMatch.groupValues[1], "购物车")
        }
        val orderMatch = Regex("^(?:帮我|请|打开|进入|调出|出示|查看|看|查)?(?:一下)?(淘宝|京东|拼多多|美团|饿了么|闲鱼)(?:的)?(?:我的)?订单$").find(clean)
        if (orderMatch != null) {
            return resolve(orderMatch.groupValues[1], "我的订单")
        }
        val hotMatch = Regex("^(?:帮我|请|打开|进入|调出|出示|查看|看|查)?(?:一下)?(微博|抖音)(?:的)?(?:热搜|热搜榜|实时热搜)$").find(clean)
        if (hotMatch != null) {
            return resolve(hotMatch.groupValues[1], "热搜")
        }
        val musicMatch = Regex("^(?:帮我|请|打开|进入|调出|出示|查看|看|查|播放|听)?(?:一下)?网易云(?:音乐)?(?:的)?(每日推荐|我喜欢|红心歌单)$").find(clean)
        if (musicMatch != null) {
            return resolve("网易云音乐", musicMatch.groupValues[1])
        }
        val trafficMatch = Regex("^(?:帮我|请|打开|进入|调出|出示|查看|看|查)?(?:一下)?高德(?:地图)?(?:的)?(实时路况|路况)$").find(clean)
        if (trafficMatch != null) {
            return resolve("高德地图", "路况")
        }

        // Pattern 5: Navigation ("高德/百度/腾讯/谷歌地图导航去/路线到 XXX")
        val navMatch = Regex("^(?:帮我|请|用|打开)?(高德地图|高德|百度地图|腾讯地图|谷歌地图|Google Maps)?(?:地图)?(?:导航去|导航到|路线到|怎么去)(.+)$", RegexOption.IGNORE_CASE).find(clean)
        if (navMatch != null) {
            val mapApp = navMatch.groupValues[1].ifBlank { "高德地图" }
            val dest = navMatch.groupValues[2].trim()
            if (dest.length in 2..32) return resolve(mapApp, "导航去$dest")
        }

        if (!includeSearch) return null

        // Pattern 6: App Search across 60+ mainstream domestic & global apps ("用/在/去/打开 <App> 搜/查 <keyword>")
        val appNames = listOf(
            "淘宝", "手机淘宝", "天猫", "京东", "京东到家", "拼多多", "美团外卖", "美团", "饿了么", "大众点评",
            "唯品会", "闲鱼", "转转", "得物", "1688", "阿里巴巴", "淘特", "苏宁易购", "苏宁",
            "盒马", "盒马鲜生", "叮咚买菜", "朴朴超市", "朴朴", "山姆会员商店", "山姆",
            "携程", "携程旅行", "去哪儿", "去哪儿旅行", "同程旅行", "同程", "飞猪旅行", "飞猪", "马蜂窝",
            "高德地图", "高德", "百度地图", "腾讯地图", "谷歌地图", "Google Maps",
            "B站", "b站", "哔哩哔哩", "抖音", "抖音极速版", "快手", "快手极速版", "小红书", "知乎",
            "微博", "百度贴吧", "贴吧", "豆瓣", "脉脉", "今日头条", "百度", "手机百度", "夸克", "UC浏览器",
            "网易云音乐", "网易云", "QQ音乐", "qq音乐", "酷狗音乐", "酷狗", "酷我音乐", "咪咕音乐", "Spotify",
            "喜马拉雅", "微信读书", "番茄小说", "番茄免费小说", "七猫小说", "七猫免费小说",
            "爱奇艺", "腾讯视频", "优酷视频", "优酷", "芒果TV", "西瓜视频", "斗鱼", "虎牙直播", "虎牙",
            "汽车之家", "懂车帝", "易车", "贝壳找房", "贝壳", "链家", "安居客", "网易有道词典", "有道词典",
            "YouTube", "GitHub", "Reddit", "Twitter", "Netflix", "Amazon", "Google Play", "Play商店",
        ).sortedByDescending { it.length }.joinToString("|")

        val searchMatch = Regex(
            "^(?:帮我|请)?(?:用|在|去|打开)?($appNames)(?:里|上|中|内)?(?:搜一下|搜索一下|搜一搜|搜索|搜|找一下|查找|找|听一下|听)(.+)$",
            RegexOption.IGNORE_CASE,
        ).find(clean)
        if (searchMatch != null) {
            val app = searchMatch.groupValues[1]
            val kw = searchMatch.groupValues[2].trim().trim('「', '」', '"', '\'', '“', '”')
            if (kw.isNotEmpty() && kw.length <= 36) return resolve(app, kw)
        }

        return null
    }
}
