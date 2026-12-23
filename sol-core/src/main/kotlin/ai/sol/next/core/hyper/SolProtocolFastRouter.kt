/*
 * Copyright (c) 2026 codex go — Sol Next Project (v9.5.0 Private Hyper-Agent)
 */

package ai.sol.next.core.hyper

/**
 * **Sol Next v9.5.0 — Protocol-First, GUI-Last & Parallel Fan-Out Classifier**
 *
 * Inspects user intent in `< 0.5ms` (0 LLM tokens) and guides `SolGroundedAgent` onto the shortest
 * high-leverage execution lane:
 *  1. `DIRECT_BROWSER_HTTP`: explicit URL(s) or web reading/form tasks -> `browser_agent` (skipping Chrome GUI!)
 *  2. `PARALLEL_FANOUT`: multi-clause / comparative / multi-URL tasks -> `parallel_subagents` (concurrent workers!)
 *  3. `COMPOUND_APP_SEARCH`: "打开/在 <App> 搜索/查找 <词>" -> 1-shot `ui_compound_action(op="app_search")`!
 *  4. `STANDARD_GROUNDED`: regular interactive UI flow.
 */
object SolProtocolFastRouter {
    enum class RouteLane {
        DIRECT_BROWSER_HTTP,
        PARALLEL_FANOUT,
        COMPOUND_APP_SEARCH,
        STANDARD_GROUNDED,
    }

    data class RoutePlan(
        val lane: RouteLane,
        val extractedUrls: List<String> = emptyList(),
        val compoundApp: String = "",
        val compoundQuery: String = "",
        val parallelHints: List<String> = emptyList(),
        val systemHint: String = "",
    )

    private val URL_REGEX = Regex("""https?://[^\s\u4e00-\u9fff"'<>()\[\]]+""", RegexOption.IGNORE_CASE)
    private val PARALLEL_CUE_REGEX = Regex(
        "(同时|并行|分别|顺便|顺手|一起查|对比.*和|比价.*和|多个网页|多平台|并发)",
        RegexOption.IGNORE_CASE,
    )
    private val APP_SEARCH_REGEX = Regex(
        """^(?:帮我|请)?(?:打开|去|在|进|到)\s*([^\s，,。；;]{1,12}?)\s*(?:里|里面|中|上)?\s*(?:搜一下|搜一搜|搜索|查一下|查找|找一下|搜)\s*[「"“]?([^」"”\n]{1,40})[」"”]?$""",
        RegexOption.IGNORE_CASE,
    )

    private val MAP_TRAVEL_CANONICALS = setOf(
        "高德地图", "百度地图", "腾讯地图", "Google Maps", "携程旅行", "去哪儿旅行", "飞猪旅行", "滴滴出行",
    )

    private val SPECULATIVE_QUERY_PATTERNS = listOf(
        // "找个卖5090的商家" / "找卖 RTX 5090 的店" / "买 iPhone 16 Pro 的店铺"
        Regex("""(?:找个卖|找一家卖|查一下卖|找卖|卖|买)\s*([A-Za-z0-9\u4e00-\u9fff.+_-]+(?:\s+[A-Za-z0-9.+_-]+){0,2}?)(?:的(?:商家|店铺|店|商品|链接|卖家))"""),
        // "搜一下雷军最新的视频" / "找附近评分最高的黄焖鸡外卖" / "买个机械键盘"
        Regex("""(?:搜一下|搜一搜|搜索|查一下|查找|找一下|找个|找一家|搜|找|查|买个|买一个|买|点个|点一份|看看|看)\s*(?:(?:附近|评分最高|最便宜|好评|最新|自营|靠谱|一家|一个|关于|热门|销量最高|最好吃|性价比高)的?)*\s*([A-Za-z0-9\u4e00-\u9fff.+_-]+(?:\s+[A-Za-z0-9.+_-]+){0,2})"""),
    )

    private val MAP_ROUTE_QUERY_PATTERN = Regex(
        """(?:导航到|导航去|路线去|路线到|去|到)\s*([^\s，,。；;]{2,18}?)(?:的路线|最快|怎么走|导航|$)""",
    )

    private val TRAILING_NOISE_REGEX = Regex(
        """(?:的(?:商家|店铺|店|视频|攻略|外卖|路线|评价|价格|评论|商品|卖家)|最新的?|热门的?|外卖|视频|评论|评价|价格|攻略|并.*|然后.*|接着.*|讲价.*|砍价.*|还价.*|比价.*|总结.*|看看.*|避坑.*)$""",
    )

    /** Trims conversational/action suffixes ("雷军最新的视频并看评论" -> "雷军") cleanly in up to 3 passes. */
    fun cleanExtractedSearchKeyword(raw: String): String {
        var cur = raw.trim(' ', '「', '」', '"', '“', '”', '\'', '的', '个', '家')
        repeat(3) {
            val next = TRAILING_NOISE_REGEX.replace(cur, "").trim(' ', '「', '」', '"', '“', '”', '\'', '的', '个', '家')
            if (next == cur || next.length < 2) return@repeat
            cur = next
        }
        return cur
    }

    /**
     * Extracts a crisp target search keyword from ANY compound multi-step intent in `<0.05ms`
     * so `SolGroundedAgent` can teleport via `os.openDeepLink(app, query)` at `t = 0ms` BEFORE Turn 1!
     */
    fun extractSpeculativeSearchQuery(userIntent: String, appCanonical: String): String {
        val clean = userIntent.trim()
        if (clean.length < 4) return ""
        // Skip messaging/chat/payment apps where deep-link search shouldn't hijack contact navigation
        if (appCanonical in setOf("微信", "QQ", "支付宝", "飞书", "钉钉", "企业微信", "系统设置", "电话", "短信")) {
            return ""
        }
        // Remove the leading app mention so we only match the inner task query
        val withoutApp = clean.replace(appCanonical, " ", ignoreCase = true)
        val patterns = if (appCanonical in MAP_TRAVEL_CANONICALS) {
            SPECULATIVE_QUERY_PATTERNS + MAP_ROUTE_QUERY_PATTERN
        } else {
            SPECULATIVE_QUERY_PATTERNS
        }
        for (rx in patterns) {
            val m = rx.find(withoutApp) ?: continue
            val raw = m.groupValues[1].trim()
            val trimmed = cleanExtractedSearchKeyword(raw)
            if (trimmed.length in 2..24 && !trimmed.equals(appCanonical, ignoreCase = true)) {
                return trimmed
            }
        }
        return ""
    }

    fun classify(userIntent: String): RoutePlan {
        val clean = userIntent.trim()
        if (clean.isEmpty()) return RoutePlan(RouteLane.STANDARD_GROUNDED)

        val urls = URL_REGEX.findAll(clean).map { it.value.trimEnd('.', ',', ';', ')', '。', '，') }.distinct().toList()
        if (urls.size >= 2) {
            return RoutePlan(
                lane = RouteLane.PARALLEL_FANOUT,
                extractedUrls = urls,
                parallelHints = urls.map { "browser:$it" },
                systemHint = "[⚡ v9.5.0 协议优先并发路由] 检测到 ${urls.size} 个网页链接，优先单轮调用 `parallel_subagents` 并发启动多个 `browser` 子智能体同时抓取与分析，切勿打开系统浏览器逐个点击！",
            )
        }
        if (urls.size == 1 && !clean.contains("App") && !clean.contains("微信")) {
            return RoutePlan(
                lane = RouteLane.DIRECT_BROWSER_HTTP,
                extractedUrls = urls,
                systemHint = "[⚡ v9.5.0 协议优先直达] 检测到明确网址 ${urls.first()}，优先调用 `browser_agent(op=\"http_fetch\" 或 \"batch\")` 静默无头读取/批处理操作，比启动系统浏览器快 5–10 倍且零误触！",
            )
        }

        if (PARALLEL_CUE_REGEX.containsMatchIn(clean) && clean.length >= 12) {
            val parts = clean.split(Regex("""[，,；;。]|同时|顺便|顺手|分别|以及"""))
                .map { it.trim() }
                .filter { it.length >= 3 }
                .take(4)
            if (parts.size >= 2) {
                return RoutePlan(
                    lane = RouteLane.PARALLEL_FANOUT,
                    parallelHints = parts,
                    systemHint = "[⚡ v9.5.0 多子智能体并发扇出] 检测到多路并行子目标（${parts.joinToString(" / ")}），若其中包含调研、网页抓取、比价计算或 MCP/系统查询，优先调用 `parallel_subagents` 并发执行，耗时压缩至最慢单路！",
                )
            }
        }

        APP_SEARCH_REGEX.matchEntire(clean)?.let { m ->
            val app = m.groupValues[1].trim()
            val query = m.groupValues[2].trim()
            if (app.isNotEmpty() && query.isNotEmpty()) {
                return RoutePlan(
                    lane = RouteLane.COMPOUND_APP_SEARCH,
                    compoundApp = app,
                    compoundQuery = query,
                    systemHint = "[⚡ v9.5.0 复合原子工具] 检测到站内搜索目标（App=$app, 关键词=$query），优先 1 轮调用 `ui_compound_action(op=\"app_search\", app=\"$app\", query=\"$query\")`，把打开→定位搜索框→输入→提交合并为 1 次往返！",
                )
            }
        }

        return RoutePlan(
            lane = RouteLane.STANDARD_GROUNDED,
            systemHint = "[Sol 智能规划准则] 像经验丰富的真人助理一样先理清最短路径再动手：能并发拆解的多维度任务优先用 `parallel_subagents`（最多 6 路同步）；纯网页任务走 `browser_agent` 极速直读；站内搜索用 `ui_compound_action` 一步直达；跨天长目标存入 `goal_hub`；最终回复只说自然清晰的中文结论，绝不暴露工具名、JSON 或代码片段。",
        )
    }
}
