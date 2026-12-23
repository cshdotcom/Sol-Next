/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.core.graph

import java.util.Locale

/**
 * Pure-JVM Parallel Multi-Task Splitter & Concurrent-vs-Steer Classifier.
 *
 * Enables TRUE simultaneous multi-task execution across up to 4 independent Virtual Screens
 * directly from the user's natural voice/chat prompt:
 *  1. Splits single-sentence multi-task requests (e.g. `"同时帮我打开淘宝搜5090、打开京东搜5090、再去支付宝领积分"`,
 *     `"一边玩问道一边打开支付宝领积分"`, `"分别在淘宝和京东搜耳机"`) into 2–4 clean independent subtasks,
 *     while strictly preserving sequential cross-app data-flow chains (`"先复制微信地址再导航"`, `"查完发给妈妈"`).
 *  2. Classifies follow-up prompts while Task #1 is actively running: distinguishes a live steer/stop
 *     for Task #1 vs a brand-new independent Task #2 that should launch concurrently on Virtual Screen #2!
 */
object SolMultiTaskSplitter {

    private val SEQUENTIAL_DATA_DEPENDENCY_RE = Regex(
        "(然后把|再把|接着把|查完后?发给|查完后?告诉|搜完后?发给|复制.{0,12}(?:发给|粘贴|去|到)|把.{0,12}(?:结果|地址|链接|截图|消息|价格).{0,8}(?:发给|粘贴|填|输入|存进)|拿到.{0,10}再|导出.{0,8}发给|先.{1,16}再把|" +
            "copy.{0,24}(?:and\\s+)?(?:paste|send)\\s+it|send\\s+the\\s+(?:result|price|link|screenshot)\\s+to|then\\s+(?:send|paste|share)\\s+(?:it|that|them))",
        RegexOption.IGNORE_CASE,
    )

    private val EXPLICIT_PARALLEL_MARKER_RE = Regex(
        "(同时|同步|并行|一起|一边.+一边|顺便|顺带|另外|分别|多线程|多屏|多任务|同时执行|同步执行|" +
            "simultaneously|in\\s+parallel|at\\s+the\\s+same\\s+time|meanwhile|side\\s+by\\s+side|while\\s+\\w+ing|" +
            "同時に|並行して|ながら|동시에|함께|병렬로|en\\s+parallèle|en\\s+même\\s+temps|gleichzeitig|al\\s+mismo\\s+tiempo)",
        RegexOption.IGNORE_CASE,
    )

    private val BOTH_APPS_SHARED_ACTION_RE = Regex(
        """(?:同时|分别|并行|一起)?(?:帮我|请|去)?(?:在|用|打开)?([A-Za-z0-9\u4e00-\u9fa5]{2,8})(?:和|与|跟|及|、)([A-Za-z0-9\u4e00-\u9fa5]{2,8})(?:里|上|中)?(?:同时|分别|一起)?(搜|搜索|查|找|比价|看|逛|买|领|刷)(.{1,30})""",
    )

    private val EN_BOTH_APPS_SHARED_RE = Regex(
        """(?i)(?:please\s+)?(?:search|check|find|compare|look\s+up|buy)\s+(.{2,36}?)\s+(?:on|in)\s+(?:both\s+)?([A-Za-z0-9]{2,14})\s+and\s+([A-Za-z0-9]{2,14})""",
    )

    private val YIBIAN_SPLIT_RE = Regex("""一边([^，,。；;\n]{2,48})[，,、\s]*一边([^，,。；;\n]{2,48})""")

    private val CLAUSE_SPLIT_RE = Regex(
        """(?:[；;。\n]+|[，,、]\s*(?=(?:再|并|并且|以及|同时|同步|顺便|另外|还有|然后)?(?:打开|去|帮我|用|在|查|搜|刷|玩|领|发|看|点|逛|打|启动))|(?<!\s)\s++(?:and\s+also|and\s+then|and|while|meanwhile|,)\s+(?=(?:open|launch|search|check|play|run|go\s+to|browse|watch|send|message)\b)|[、,]\s*(?=(?:開いて|検索|起動|열고|열어|검색)))""",
        RegexOption.IGNORE_CASE,
    )

    private val CLAUSE_ACTION_START_RE = Regex(
        """^(?:同时|同步|并行|顺便|另外|还有|并且|以及|再去|再|然后|接着|帮我|请帮我|请|also|then|meanwhile|please|simultaneously)?\s*(?:打开|启动|去|用|在|搜|搜索|查|刷|玩|打|领|领取|逛|看|听|买|发|给|做|清|点|run|open|launch|search|play|check|browse|watch|find|compare|go\s+to|開いて|起動|検索|열어|열고|검색|ouvrir|öffnen|abrir)""",
        RegexOption.IGNORE_CASE,
    )

    private val STEER_OR_CONTROL_RE = Regex(
        """^(?:停|停止|别动|取消|暂停|继续|恢复|接着|换一个|换个|点第|选第|往下|往上|返回|退出|算了|不对|不是这个|不要买|别买|确认|好的|行|可以|慢点|快点|等一下|stop|cancel|pause|resume|back|wait|hold\s+on|never\s+mind|don't|scroll\s+(?:up|down)|click\s+#?\d+|止めて|キャンセル|一時停止|멈춰|취소|arrête|stopp|detener)\b""",
        RegexOption.IGNORE_CASE,
    )

    /** Canonical known app keywords (China + Global) for distinct-app parallelism detection. */
    private val KNOWN_APP_ALIASES: List<Pair<String, List<String>>> = listOf(
        "taobao" to listOf("淘宝", "taobao"),
        "jd" to listOf("京东", "jd"),
        "pdd" to listOf("拼多多", "pdd", "temu"),
        "alipay" to listOf("支付宝", "alipay"),
        "wechat" to listOf("微信", "wechat"),
        "douyin" to listOf("抖音", "douyin", "tiktok"),
        "kuaishou" to listOf("快手", "kuaishou"),
        "xhs" to listOf("小红书", "xiaohongshu", "rednote"),
        "bilibili" to listOf("b站", "哔哩哔哩", "bilibili"),
        "meituan" to listOf("美团", "meituan"),
        "eleme" to listOf("饿了么", "淘宝闪购"),
        "amap" to listOf("高德", "高德地图"),
        "baidu_map" to listOf("百度地图"),
        "didi" to listOf("滴滴", "uber", "grab"),
        "qqmusic" to listOf("qq音乐"),
        "qq" to listOf("qq"),
        "weibo" to listOf("微博", "weibo"),
        "zhihu" to listOf("知乎", "zhihu"),
        "xianyu" to listOf("闲鱼"),
        "ctrip" to listOf("携程", "trip.com", "booking"),
        "12306" to listOf("12306"),
        "netease_music" to listOf("网易云", "网易云音乐"),
        "feishu" to listOf("飞书", "lark"),
        "dingtalk" to listOf("钉钉", "dingtalk"),
        "asktao" to listOf("问道"),
        "hok" to listOf("王者荣耀", "王者", "honor of kings"),
        "jcc" to listOf("金铲铲", "云顶", "tft"),
        "hlddz" to listOf("斗地主", "欢乐斗地主"),
        "genshin" to listOf("原神", "genshin"),
        "settings" to listOf("设置", "系统设置", "settings"),
        "browser" to listOf("浏览器", "chrome", "firefox", "safari"),
        "amazon" to listOf("amazon", "アマゾン", "아마존"),
        "ebay" to listOf("ebay"),
        "shopee" to listOf("shopee", "lazada"),
        "youtube" to listOf("youtube", "ユーチューブ", "유튜브"),
        "instagram" to listOf("instagram", "ig"),
        "whatsapp" to listOf("whatsapp"),
        "telegram" to listOf("telegram", "tg"),
        "spotify" to listOf("spotify"),
        "gmail" to listOf("gmail", "outlook"),
        "maps" to listOf("google maps", "maps", "マップ", "지도"),
        "x_twitter" to listOf("twitter", "x.com", "x"),
        "reddit" to listOf("reddit"),
        "notion" to listOf("notion"),
        "slack" to listOf("slack"),
        "discord" to listOf("discord"),
        "line" to listOf("line", "ライン"),
        "kakao" to listOf("kakaotalk", "카카오톡", "naver", "네이버"),
        "netflix" to listOf("netflix"),
    )

    private fun isAsciiWordChar(ch: Char): Boolean = ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9'

    /**
     * Precompiled boundary-safe alias matchers:
     * Any alias starting/ending with ASCII alphanumeric chars is wrapped with `(?<![a-z0-9])` / `(?![a-z0-9])`
     * (strict word boundary against ASCII letters/digits while still matching CJK-adjacent forms like `打开ig` or `用tg`),
     * preventing `"flight"`, `"right"`, `"online"`, `"airline"`, `"deadline"`, `"bitmaps"`, `"next"` from misfiring!
     */
    private val COMPILED_APP_MATCHERS: List<Pair<String, List<Regex>>> = KNOWN_APP_ALIASES.map { (canonical, aliases) ->
        canonical to aliases.map { rawAlias ->
            val alias = rawAlias.lowercase(Locale.ROOT)
            val escaped = Regex.escape(alias)
            val prefix = if (alias.isNotEmpty() && isAsciiWordChar(alias.first())) "(?<![a-z0-9])" else ""
            val suffix = if (alias.isNotEmpty() && isAsciiWordChar(alias.last())) "(?![a-z0-9])" else ""
            Regex("$prefix$escaped$suffix")
        }
    }

    fun extractTargetAppKey(text: String): String? {
        val lower = text.lowercase(Locale.ROOT)
        for ((canonical, matchers) in COMPILED_APP_MATCHERS) {
            if (matchers.any { it.containsMatchIn(lower) }) return canonical
        }
        return null
    }

    /**
     * Splits a compound multi-task instruction into 2–4 independent parallel subtasks, or returns
     * an empty list when the prompt is a single task or a sequential data-dependent workflow.
     */
    private val sharedRead = Regex(
        """^(?:请)?(?:帮我)?(?:同时|分别|并行|一起)?(?:去|在|用|打开)?\s*([^，,；;。\n]{2,22}?(?:和|与|跟|及|、|，|,)[^；;。\n]{2,}?)(?:里|上|中)?(?:同时|分别|一起)?\s*(询价|查询|搜索|检索|对比|比较|比价|查找|查看|调研|找|查|搜|看)\s*(.{1,300})$""",
    )
    private val readBoundary = Regex("""(然后|接着|之后|再去|再发|登录|支付|下单|购买|发给|发送|私信|联系|加购|删除|取消|提交订单|转账|预约|订票|发布|复制|粘贴|修改|留言|下单|给我发|问卖家|[；;\n])""")

    // Explicit sequential requests share the same text/voice entry point as ordinary tasks.
    private val relayHeader = Regex("""^(?:接力(?:执行|任务)?|依次执行|relay)\s*[:：]\s*""",RegexOption.IGNORE_CASE)
    fun splitRelay(input:String):List<String> =
        splitRelayOrdered(input).takeIf { it.size <= 4 }.orEmpty()

    /** Full ordered workflow. Screen concurrency is a separate execution decision. */
    fun splitRelayOrdered(input:String):List<String> {
        val text=input.trim()
        if (!relayHeader.containsMatchIn(text)) return emptyList()
        return text.replaceFirst(relayHeader,"").split(Regex("""[；;\n]+""")).map { it.trim() }
            .filter { it.isNotEmpty() }.takeIf { it.size>=2 }.orEmpty()
    }

    fun splitParallelTasks(rawInput: String, maxTasks: Int = 4): List<String> =
        if (maxTasks < 2) emptyList()
        else splitParallelTasksOrdered(rawInput).takeIf { it.size <= maxTasks }.orEmpty()

    // Split at the next launch, not at punctuation within an app's instructions. In particular,
    // "Open A; read screen" must remain one goal even if the next launch uses a different language.
    private const val LAUNCH = """(?:打开|启动|进入|(?:open|launch)\s+)"""
    private const val PARALLEL = """(?:同时|并行|一起|(?:使用|用)?(?:多屏|分屏|双屏|三屏|四屏)(?:并行|同时)?|simultaneously\b|in parallel\b|meanwhile\b)"""
    private val launchHeader = Regex(
        """^(?:请帮我|请|帮我|please\b)?\s*($PARALLEL)?[\s，,：:]*+(?:请帮我|请|帮我|please\b)?\s*(?=$LAUNCH)""",
        RegexOption.IGNORE_CASE,
    )
    private val launchBoundary = Regex(
        """(?:[、，,。；;\n]+\s*+|(?:以及|和|与|同时|并行|\b(?:and|meanwhile)\b)\s*+)(?:$PARALLEL[\s，,：:]*+)?(?:请帮我|帮我|请|please\b)?\s*(?=$LAUNCH)""",
        RegexOption.IGNORE_CASE,
    )
    private val concurrentCue = Regex(PARALLEL, RegexOption.IGNORE_CASE)
    private val launchVerb = Regex("^$LAUNCH", RegexOption.IGNORE_CASE)
    private val firstLaunch = Regex(
        """^[，,：:；;\s]*+(?:并行执行|并行|同时|分别|执行|to\b)?[，,：:；;\s]*+(?:一个|one\s+to\s+)?(?=$LAUNCH)""",
        RegexOption.IGNORE_CASE,
    )
    private val nextLaunch = Regex("""([，,、；;]\s*+)(?:另一个|一个|another\s+to\s+)(?=$LAUNCH)""", RegexOption.IGNORE_CASE)
    private val sharedNames = Regex("""[、，,和与及]|\band\b""", RegexOption.IGNORE_CASE)
    private val extraClause = Regex("""[，,。；;\n、]""")
    private val orderedOrConditional = Regex(
        """然后|之后|接着|再打开|如果|否则|不要|请勿|禁止|先别|根据以上|上述结果|(?:全局条件|统一要求|条件)[:：]|\b(?:then|unless|if|never|without|don't|do not)\b""",
        RegexOption.IGNORE_CASE,
    )

    /** Explicit parallel launches only. Return the whole ordered queue, regardless of screen capacity. */
    fun concurrentLaunches(input: String, installed: Set<String> = emptySet()): List<String> {
        if (input.length !in 6..4096) return emptyList()
        val original = input.trim().trimEnd('。', '！', '!')
        val screens = ScreenChoice.screenPrefix(original)
        val text = if (screens == null) original else {
            val rest = original.substring(screens.length)
            if (!firstLaunch.containsMatchIn(rest)) return emptyList()
            "同时" + nextLaunch.replace(firstLaunch.replaceFirst(rest, ""), "$1")
        }
        val header = launchHeader.find(text) ?: return emptyList()
        if (!concurrentCue.containsMatchIn(text) || ScreenChoice.singleOnly(original) ||
            orderedOrConditional.containsMatchIn(text) || SEQUENTIAL_DATA_DEPENDENCY_RE.containsMatchIn(text) ||
            ExecutionPolicy.risky(text)) return emptyList()
        val body = text.substring(header.value.length)
        val separators = launchBoundary.findAll(body).toList()
        if (header.groupValues[1].isEmpty() && separators.none { concurrentCue.containsMatchIn(it.value) }) return emptyList()
        if (separators.isNotEmpty()) {
            val goals = launchBoundary.split(body).map { it.trim() }
            if (goals.any { launchVerb.replaceFirst(it, "").isBlank() ||
                    (extraClause.containsMatchIn(it) && ai.sol.next.core.agent.LocalScreenAgent.parse(it) == null) }) return emptyList()
            return goals
        }
        // Expand a shared verb only for independently identifiable labels. Never split query terms.
        val verb = launchVerb.find(body)?.value ?: return emptyList()
        val names = sharedNames.split(body.substring(verb.length)).map { it.trim() }
        if (names.size < 2 || names.any { it.isBlank() ||
                (it !in installed && SolInstantIntentLauncher.resolvePackageName(it) == null) }) return emptyList()
        return names.map { verb + it }
    }

    /** Returns every independent task in source order. An empty list leaves the original request intact. */
    fun splitParallelTasksOrdered(rawInput: String): List<String> {
        val text = rawInput.trim()
        if (text.length < 6 || relayHeader.containsMatchIn(text)) return emptyList()
        concurrentLaunches(text).takeIf { it.isNotEmpty() }?.let { return it }
        // Never parallelize sequential cross-app data-flow chains (e.g. "复制微信地址再导航")
        if (SEQUENTIAL_DATA_DEPENDENCY_RE.containsMatchIn(text)) return emptyList()

        val rawClauses = CLAUSE_SPLIT_RE.split(text).map { cleanSubtask(it) }.filter { it.isNotEmpty() }
        val multiple = rawClauses.count { it.length >= 3 } >= 2
        if (!multiple) sharedRead.matchEntire(text)?.let { m ->
            val names = m.groupValues[1].split(Regex("[和与跟及、，,]")).map { it.trim() }
            val action = m.groupValues[2] + m.groupValues[3]
            val keys = names.map { extractTargetAppKey(it) ?: it.lowercase(Locale.ROOT) }
            val explicit = text.contains("分别") || text.contains("并行") || text.contains("同时")
            if (names.size < 2 || keys.distinct().size != names.size ||
                names.any { it.length !in 2..22 || it.contains("打开") || it.startsWith("先") } ||
                readBoundary.containsMatchIn(action) ||
                (!explicit && names.any { extractTargetAppKey(it) == null })) return emptyList()
            return names.map { "打开$it$action" }
        }

        // Pattern 1: "一边 A 一边 B" (only split when targeting 2 distinct apps, NOT single-app "一边看视频一边点赞"!)
        YIBIAN_SPLIT_RE.matchEntire(text)?.let { m ->
            val a = cleanSubtask(m.groupValues[1])
            val b = cleanSubtask(m.groupValues[2])
            val k1 = extractTargetAppKey(a)
            val k2 = extractTargetAppKey(b)
            if (a.length >= 2 && b.length >= 2 && k1 != null && k2 != null && k1 != k2) {
                return listOf(a, b)
            }
        }

        // Pattern 2: "分别在/同时在 淘宝和京东 搜5090" (shared action across 2 distinct apps — ONLY when not already multi-clause!)
        if (!multiple) {
            BOTH_APPS_SHARED_ACTION_RE.matchEntire(text)?.let { m ->
                val app1 = m.groupValues[1].trim()
                val app2 = m.groupValues[2].trim()
                val verb = m.groupValues[3].trim()
                val obj = m.groupValues[4].trim()
                val k1 = extractTargetAppKey(app1)
                val k2 = extractTargetAppKey(app2)
                if (k1 != null && k2 != null && k1 != k2 && obj.isNotEmpty() && !app2.startsWith("打开")) {
                    return listOf("打开${app1}${verb}${obj}", "打开${app2}${verb}${obj}")
                }
            }
        }

        // Pattern 2b: English "search X on Amazon and eBay" / "compare X in Taobao and JD"
        if (!multiple) {
            EN_BOTH_APPS_SHARED_RE.matchEntire(text)?.let { m ->
                val obj = m.groupValues[1].trim()
                val app1 = m.groupValues[2].trim()
                val app2 = m.groupValues[3].trim()
                val k1 = extractTargetAppKey(app1)
                val k2 = extractTargetAppKey(app2)
                if (k1 != null && k2 != null && k1 != k2 && obj.isNotEmpty()) {
                    return listOf("Open $app1 and search $obj", "Open $app2 and search $obj")
                }
            }
        }

        // Pattern 3: Numbered or clause-separated multi-task list (e.g. "1. ... 2. ..."; NEVER splits decimals like "1.5"!)
        val numbered = Regex("""(?:^|[\n\s])([1-9]\d*)(?:\.(?!\d)\s*|[、)）]\s*)""")
        val markers = numbered.findAll(text).toList()
        if (markers.size >= 2) {
            val header=text.substring(0,markers.first().range.first).trim().trimEnd(':','：')
            val plainHeader=Regex("""(?i)(?:(?:please|请|帮我|请帮我)\s*)?(?:同时|并行|分别|in parallel|simultaneously)(?:执行|完成)?(?:以下)?(?:任务)?""")
            // A budget or other instruction before the list applies to the whole request.
            if (header.isNotEmpty() && !plainHeader.matches(header)) return emptyList()
            val sequence=markers.map { it.groupValues[1].toIntOrNull() }
            if (sequence != (1..markers.size).toList()) return emptyList()
            val parts=markers.mapIndexed { i,m ->
                cleanSubtask(text.substring(m.range.last+1,markers.getOrNull(i+1)?.range?.first ?: text.length))
            }
            if (parts.any { it.length<2 }) return emptyList()
            if (EXPLICIT_PARALLEL_MARKER_RE.containsMatchIn(text) || countDistinctApps(parts)>=2) return parts
            return emptyList()
        }

        if (rawClauses.size >= 2) {
            val actionable = rawClauses.filter { CLAUSE_ACTION_START_RE.containsMatchIn(it) || extractTargetAppKey(it) != null }
            val distinctApps = countDistinctApps(actionable)
            val hasExplicitParallel = EXPLICIT_PARALLEL_MARKER_RE.containsMatchIn(text)
            // Split into parallel tasks if:
            //  - >= 2 distinct apps across actionable clauses (e.g. "打开淘宝搜5090，打开京东搜5090，再打开支付宝领积分"), OR
            //  - explicit parallel keyword ("同时/并行/同步") + >= 2 independent actionable clauses!
            if (actionable.size >= 2 && (distinctApps >= 2 || hasExplicitParallel)) {
                // Keep global constraints and unclassified clauses in the original request.
                // Dropping them would silently change the user's instructions.
                return if (actionable.size == rawClauses.size) actionable else emptyList()
            }
        }

        return emptyList()
    }

    /**
     * Decides whether a new user prompt submitted WHILE Task #1 is actively running should spawn
     * concurrently on a parallel Virtual Screen (leaving Task #1 running uninterrupted!) rather
     * than steering or cancelling Task #1.
     */
    fun shouldRunConcurrentlyWithActiveTask(
        newInput: String,
        activeIntent: String,
        activeAppPkg: String = "",
    ): Boolean {
        val clean = newInput.trim()
        if (clean.length < 4) return false
        if (STEER_OR_CONTROL_RE.containsMatchIn(clean)) return false
        if (SEQUENTIAL_DATA_DEPENDENCY_RE.containsMatchIn(clean)) return false

        val hasExplicitAddOn = Regex(
            "(同时|同步|顺便|顺带|另外|再开一个|后台再|并行|也帮我|同时帮我|再去打开|帮我再打开|" +
                "also\\s+(?:open|check|search|run)|meanwhile|in\\s+parallel|at\\s+the\\s+same\\s+time|on\\s+another\\s+screen|同時に|동시에)",
            RegexOption.IGNORE_CASE,
        ).containsMatchIn(clean)
        val newApp = extractTargetAppKey(clean)
        val curApp = extractTargetAppKey(activeIntent) ?: extractTargetAppKey(activeAppPkg)

        // If user explicitly requests another app while Task #1 is running in a DIFFERENT app -> run simultaneously!
        if (newApp != null && curApp != null && newApp != curApp && CLAUSE_ACTION_START_RE.containsMatchIn(clean)) {
            return true
        }
        // If user explicitly uses concurrent add-on phrasing ("顺便/另外/同时/后台再...") with an actionable task -> run simultaneously!
        if (hasExplicitAddOn && (newApp != null || CLAUSE_ACTION_START_RE.containsMatchIn(clean))) {
            return true
        }
        return false
    }

    private fun countDistinctApps(clauses: List<String>): Int =
        clauses.asSequence().mapNotNull { extractTargetAppKey(it) }.distinct().take(2).count()

    private val leadingJoiner = Regex("""^(?:同时|同步|并行|顺便|顺带|另外|还有|并且|以及|再去|再|然后|接着|帮我|请帮我|请)[，,、\s]*""")

    private fun cleanSubtask(raw: String): String =
        raw.trim()
            .replace(leadingJoiner,"")
            .trim(' ', '，', ',', '。', '；', ';', '、')
}
