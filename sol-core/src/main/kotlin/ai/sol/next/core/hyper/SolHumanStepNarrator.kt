/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project (v9.5.0 Natural-Language Flow Visualizer)
 */

package ai.sol.next.core.hyper

/**
 * Translates any internal agent / browser / multi-agent / Android OS tool step into warm,
 * zero-code natural Chinese progress sentences so regular users NEVER see raw JSON,
 * truncated arguments, package names, coordinates, element IDs, or developer identifiers.
 */
object SolHumanStepNarrator {

    data class HumanStep(
        val stageTag: String,
        val headline: String,
        val isParallel: Boolean = false,
    )

    private val PACKAGE_LABELS = mapOf(
        "com.ss.android.ugc.aweme" to "抖音",
        "com.tencent.mm" to "微信",
        "com.taobao.taobao" to "淘宝",
        "com.jingdong.app.mall" to "京东",
        "com.xunmeng.pinduoduo" to "拼多多",
        "com.xingin.xhs" to "小红书",
        "tv.danmaku.bili" to "哔哩哔哩",
        "com.sankuai.meituan" to "美团",
        "me.ele" to "饿了么",
        "com.autonavi.minimap" to "高德地图",
        "com.baidu.BaiduMap" to "百度地图",
        "com.eg.android.AlipayGphone" to "支付宝",
        "com.android.settings" to "系统设置",
    )

    // All regexes pre-compiled at object init (zero per-call Regex allocations during Compose rendering!)
    private val JSON_COMPLETE_REGEX = Regex("""\{[\s\S]*?\}""")
    private val JSON_TRUNCATED_TAIL_REGEX = Regex("""[\{\[][^\n]*$""")
    private val RAW_DEV_TOKEN_REGEX = Regex(
        """(?:\b(?:id|x|y|uid|op|tab|tabId|elapsedMs|ok|status|launch|report_id|step|maxChars)\s*=\s*[^\s,，。;；]+|#\d+|@?\(\s*\d+\s*,\s*\d+\s*\)|@\d+,\d+|\[g_[a-zA-Z0-9]+\]|\b\d+\s*(?:ms|µs|us)\b|\bhttp_fetch\(\d+\))""",
        RegexOption.IGNORE_CASE,
    )
    private val PKG_REGEX = Regex("""\b(?:com|cn|org|net|tv|me|ai|air|ctrip|us|android|notion|cmb)\.[a-zA-Z0-9_]+(?:\.[a-zA-Z0-9_]+){1,4}\b""")
    private val WORKER_TAG_REGEX = Regex("""\[w\d+/\w+]""")
    private val BROWSER_TOOL_REGEX = Regex("""browser_agent|浏览器/(?:http_fetch|batch|dom_snapshot|extract_links|extract_tables)""", RegexOption.IGNORE_CASE)
    private val URL_EXTRACT_REGEX = Regex("""https?://([^\s/]+)[^\s]*""")
    private val COMPOUND_SEARCH_REGEX = Regex("""ui_compound_action|原子宏/app_search""", RegexOption.IGNORE_CASE)
    private val COMPOUND_FORM_REGEX = Regex("""原子宏/fill_form""", RegexOption.IGNORE_CASE)
    private val SKILL_TOOL_REGEX = Regex("""skill_hub|技能书/\w+""", RegexOption.IGNORE_CASE)
    private val GOAL_TOOL_REGEX = Regex("""goal_hub|长期目标/\w+""", RegexOption.IGNORE_CASE)
    private val SPARK_TOOL_REGEX = Regex("""spark_notes|闪念盒/\w+""", RegexOption.IGNORE_CASE)
    private val DESKTOP_TOOL_REGEX = Regex("""desktop_cli|电脑终端/\w+""", RegexOption.IGNORE_CASE)
    private val MD_NOISE_REGEX = Regex("""[`*_<>|]+""")
    private val MULTI_SEP_REGEX = Regex("""\s*[:：·•\-]{2,}\s*""")
    private val MULTI_SPACE_REGEX = Regex("""\s+""")
    private val LEADING_GLYPH_REGEX = Regex("""^[\s✓✗✕⚡👁🗺️▶⚠⟳🧭✦•·:\->]+""")

    /** Converts a raw execution step log into a human-friendly stage badge + clean Chinese sentence. */
    fun humanize(rawStep: String): HumanStep {
        val trimmed = LEADING_GLYPH_REGEX.replace(rawStep.trim(), "").trim()
        if (trimmed.isEmpty()) return HumanStep("推进", "正在稳步推进当前步骤…")

        // Single-pass package-name -> friendly Chinese app name replacement
        val cleaned = PKG_REGEX.replace(trimmed) { mr ->
            SolAppPlaybookAtlas.resolveAppName(mr.value) ?: PACKAGE_LABELS[mr.value] ?: "目标应用"
        }

        val lower = cleaned.lowercase()
        val parallelHit = lower.contains("parallel_subagents") ||
            lower.contains("swarm_parallel") ||
            WORKER_TAG_REGEX.containsMatchIn(cleaned) ||
            cleaned.contains("多智能体") ||
            cleaned.contains("蜂群") ||
            cleaned.contains("位分身") ||
            cleaned.contains("多分身") ||
            cleaned.contains("同步并行") ||
            cleaned.contains("多屏并行")

        val (stage, text) = when {
            parallelHit -> "并行协作" to stripCodeNoise(
                cleaned
                    .replace("parallel_subagents", "派出多位分身同步并行处理", ignoreCase = true)
                    .let { WORKER_TAG_REGEX.replace(it, "分身") },
            ).ifBlank { "已派出多位分身同步并行调研与汇总" }

            lower.contains("desktop_cli") || cleaned.contains("电脑终端") || cleaned.contains("远程编程") -> "电脑协同" to stripCodeNoise(
                DESKTOP_TOOL_REGEX.replace(cleaned, "正在指挥电脑端编程助手"),
            ).ifBlank { "正在与电脑端编程助手实时协同" }

            lower.contains("open_media") -> "影音播放" to stripCodeNoise(
                cleaned.replace("open_media", "正在处理开源音乐/视频媒体", ignoreCase = true),
            ).ifBlank { "正在为你查找或播放开放音视频" }

            lower.contains("open_map") -> "地图导航" to stripCodeNoise(
                cleaned.replace("open_map", "正在通过开源地图规划路线", ignoreCase = true),
            ).ifBlank { "正在为你规划路线与检索地点" }

            lower.contains("open_office") -> "文档办公" to stripCodeNoise(
                cleaned.replace("open_office", "正在生成并同步办公文档", ignoreCase = true),
            ).ifBlank { "正在为你生成文档并准备互通 WPS" }

            lower.contains("power_kit") -> "端侧秒算" to stripCodeNoise(
                cleaned.replace("power_kit", "正在端侧毫秒级精确处理", ignoreCase = true),
            ).ifBlank { "正在端侧精准计算与转换" }

            lower.contains("browser_agent") || lower.contains("web_deep_research") || cleaned.contains("浏览器/") || cleaned.contains("全网深研") -> "极速直读" to stripCodeNoise(
                BROWSER_TOOL_REGEX.replace(cleaned, "正在极速直读网页内容")
                    .replace("web_deep_research", "正在全网深度调研", ignoreCase = true)
                    .let { URL_EXTRACT_REGEX.replace(it, "（$1）") },
            ).ifBlank { "正在后台极速直读网页正文" }

            lower.contains("ui_compound_action") || cleaned.contains("原子宏/") -> "一步直达" to stripCodeNoise(
                COMPOUND_SEARCH_REGEX.replace(cleaned, "直达应用并搜索")
                    .let { COMPOUND_FORM_REGEX.replace(it, "自动填写页面表单") },
            ).ifBlank { "正在一步直达目标页面" }

            lower.contains("ui_action_chain") || lower.contains("ui_tap_sequence") || cleaned.contains("连贯操作") -> "连贯操作" to stripCodeNoise(
                cleaned
                    .replace("ui_action_chain", "正在连贯执行多步界面操作", ignoreCase = true)
                    .replace("ui_tap_sequence", "正在连续精准操作", ignoreCase = true),
            ).ifBlank { "正在连贯完成多步界面操作" }

            lower.contains("app_open") || cleaned.contains("直达应用") || cleaned.contains("预直达") || cleaned.contains("瞬移直达") -> "打开应用" to stripCodeNoise(
                cleaned
                    .replace("app_open", "正在打开", ignoreCase = true)
                    .replace("直达应用", "正在打开", ignoreCase = true),
            ).ifBlank { "正在进入目标应用" }

            lower.contains("ui_click") || cleaned.contains("精准点击") -> "轻点交互" to stripCodeNoise(
                cleaned
                    .replace("ui_click", "轻点页面按钮", ignoreCase = true)
                    .replace("精准点击", "轻点", ignoreCase = true),
            ).ifBlank { "正在轻点目标按钮" }

            lower.contains("ui_type") || cleaned.contains("安全输入") || cleaned.contains("输入内容") -> "输入内容" to stripCodeNoise(
                cleaned
                    .replace("ui_type", "输入内容", ignoreCase = true)
                    .replace("安全输入", "输入内容", ignoreCase = true),
            ).ifBlank { "正在填写目标内容" }

            lower.contains("ui_scroll") || lower.contains("ui_gesture") || cleaned.contains("弧线滑动") || cleaned.contains("滚动") -> "浏览页面" to stripCodeNoise(
                cleaned
                    .replace("ui_scroll_collect", "滑动浏览并收集页面信息", ignoreCase = true)
                    .replace("ui_scroll", "滑动浏览页面", ignoreCase = true)
                    .replace("ui_gesture", "滑动页面", ignoreCase = true)
                    .replace("Rust 弧线滑动", "顺滑翻看页面", ignoreCase = true),
            ).ifBlank { "正在翻看更多页面内容" }

            lower.contains("ui_navigate") -> "页面切换" to stripCodeNoise(
                cleaned.replace("ui_navigate", "切换页面", ignoreCase = true),
            ).ifBlank { "正在返回或切换页面" }

            lower.contains("ui_inspect") || cleaned.contains("视觉观察") -> "观察界面" to "正在确认当前屏幕信息"
            lower.contains("realtime_play") -> "实时托管" to "正在实时观察画面并操作"
            lower.contains("skill_hub") || cleaned.contains("技能书/") -> "复用经验" to stripCodeNoise(
                SKILL_TOOL_REGEX.replace(cleaned, "调用已学熟练流程"),
            ).ifBlank { "正在复用已记住的熟练流程" }

            lower.contains("goal_hub") || cleaned.contains("长期目标/") -> "规划目标" to stripCodeNoise(
                GOAL_TOOL_REGEX.replace(cleaned, "同步更新长期目标进度"),
            ).ifBlank { "正在同步长期目标进度" }

            lower.contains("spark_notes") || cleaned.contains("闪念盒/") -> "检索记忆" to stripCodeNoise(
                SPARK_TOOL_REGEX.replace(cleaned, "查询本地灵感闪念"),
            ).ifBlank { "正在查找相关灵感闪念" }

            lower.contains("task_report_query") -> "查阅报告" to "正在调取历史任务报告要点"
            lower.contains("mcp_a2a_call") || lower.contains("connector_plugin") -> "扩展协作" to stripCodeNoise(
                cleaned
                    .replace("mcp_a2a_call", "调用扩展协作服务", ignoreCase = true)
                    .replace("connector_plugin", "同步消息到外部服务", ignoreCase = true),
            ).ifBlank { "正在联动外部协作服务" }

            lower.contains("sys_action") || lower.contains("os_sys_shell") || cleaned.contains("系统指令") -> "系统直连" to stripCodeNoise(
                cleaned
                    .replace("sys_action", "调用系统快捷能力", ignoreCase = true)
                    .replace("os_sys_shell", "读取系统状态", ignoreCase = true)
                    .replace("系统指令", "读取系统状态", ignoreCase = true),
            ).ifBlank { "正在直连系统能力" }

            lower.contains("task_finish") || cleaned.contains("完成") || cleaned.contains("汇总") -> "核验交付" to stripCodeNoise(
                cleaned.replace("task_finish", "已核验结果并整理回复", ignoreCase = true),
            ).ifBlank { "已核验结果并整理清晰回复" }

            cleaned.contains("规划") || cleaned.contains("计划") || cleaned.contains("分析") || cleaned.contains("推理") -> "智能规划" to stripCodeNoise(cleaned)

            else -> "稳步推进" to stripCodeNoise(cleaned)
        }

        val finalHeadline = text.take(54).ifBlank { "正在为你处理当前步骤…" }
        return HumanStep(stageTag = stage, headline = finalHeadline, isParallel = parallelHit)
    }

    private val OBFUSCATED_VIEW_ID_TAIL_REGEX = Regex("""(轻点|点击)\s*[「『]?([a-z][a-z0-9_]{1,4})[」』]?\s*$""")

    private fun stripCodeNoise(input: String): String {
        var s = input
        s = JSON_COMPLETE_REGEX.replace(s, "")
        s = JSON_TRUNCATED_TAIL_REGEX.replace(s, "")
        s = RAW_DEV_TOKEN_REGEX.replace(s, "")
        s = MD_NOISE_REGEX.replace(s, " ")
        s = MULTI_SEP_REGEX.replace(s, " · ")
        s = MULTI_SPACE_REGEX.replace(s, " ")
        s = LEADING_GLYPH_REGEX.replace(s, "").trim().trimEnd('·', ':', '：', '-', ',')
        s = OBFUSCATED_VIEW_ID_TAIL_REGEX.replace(s, "$1页面目标")
        return s.trim()
    }
}
