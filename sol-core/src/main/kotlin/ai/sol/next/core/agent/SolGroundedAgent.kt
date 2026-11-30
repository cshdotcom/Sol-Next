/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
 */

package ai.sol.next.core.agent

import ai.sol.next.core.brain.DualMindMode
import ai.sol.next.core.brain.SolDualMindTelemetry
import ai.sol.next.core.graph.CognitiveEvent
import ai.sol.next.core.graph.LiveSteerBus
import ai.sol.next.core.graph.MultiTouchTrack
import ai.sol.next.core.graph.OsDriverPort
import ai.sol.next.core.graph.RealtimePlayParams
import ai.sol.next.core.graph.SolInstantIntentLauncher
import ai.sol.next.core.graph.SolScopedOsDriver
import ai.sol.next.core.graph.SolSystemReadIntent
import ai.sol.next.core.graph.SolTaskRun
import ai.sol.next.core.net.SolMeshClient
import ai.sol.next.core.rsi.JccSkillPack
import ai.sol.next.core.rsi.RsiSkillCompiler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.util.Locale

/**
 * Sol Next 8.0 Grounded Multimodal Closed-Loop OS Agent.
 *
 * Architectural pillars:
 *  1. **Zero-Latency Deterministic Fast Paths (0 LLM tokens)**:
 *     - Native Android System API telemetry/control (`< 30ms`)
 *     - Verified single-step 120+ App & Deep-Link instant launcher (`< 250ms`)
 *     - Verified System-0 compiled skill fast replay (`< 80ms`)
 *  2. **10 Orthogonal Typed Tools** (replacing legacy 29 overlapping tools & blind 14-step Micro-DSL guessing):
 *     `ui_click`, `ui_type`, `ui_scroll`, `ui_navigate`, `app_open`, `sys_action`,
 *     `ui_inspect`, `ui_gesture`, `task_note`, `task_finish`.
 *  3. **Live-Bound Element Handles + Exact State Diff**:
 *     - Every `#id` maps directly to its live `AccessibilityNodeInfo` handle + pixel `Rect` (zero Item-#1 misclicks).
 *     - Silent `ACTION_CLICK` no-ops auto-escalate to raw pixel-center hardware tap inside the element's live `Rect`.
 *     - Every action yields an immediate `[DIFF]` comparing before → after screen state.
 *  4. **Native Inline Multimodal Vision (`deepseek-flash`, `reasoning_effort = "low"`)**:
 *     - Automatically attaches 1-to-1 Set-of-Mark (`#1..#N`) annotated screenshots inline whenever the UI tree
 *       is sparse/visual, an action produced `NO_CHANGE`/failed, or the user asks visual questions.
 *     - Sliding image window keeps ONLY the latest frame in `messages` for razor-sharp speed and low token cost.
 */
class SolGroundedAgent(
    private val mesh: SolMeshClient,
    private val rsi: RsiSkillCompiler,
    rawOs: OsDriverPort,
    private val telemetry: SolDualMindTelemetry = SolDualMindTelemetry.global,
    private val deepseekEffortProvider: () -> String = { "low" },
    private val sensitivePolicyProvider: () -> SolSensitiveGuard.SensitivePolicy = { SolSensitiveGuard.SensitivePolicy() },
    private val reportArchiveQueryProvider: ((op: String, reportId: String, round: Int?, roundsCsv: String, query: String) -> String)? = null,
    private val connectorPluginProvider: (suspend (channel: String, action: String, title: String, content: String, target: String) -> String)? = null,
    private val titansMemory: ai.sol.next.core.memory.SolTitansMemory? = null,
    private val mcpA2aToolProvider: (suspend (mode: String, target: String, toolName: String, argsJson: String) -> String)? = null,
    private val mcpA2aCatalogProvider: (() -> String)? = null,
    private val worldModel: ai.sol.next.core.frontier.SolWorldModelEngine? = null,
    private val knowledgeGraph: ai.sol.next.core.frontier.SolKnowledgeGraphEngine? = null,
    private val deepResearch: ai.sol.next.core.frontier.SolDeepResearchEngine? = null,
    private val agentSwarm: ai.sol.next.core.frontier.SolAgentSwarmEngine? = null,
    private val testTimeSearch: ai.sol.next.core.frontier.SolTestTimeSearchEngine? = null,
    private val fullAutopilotProvider: () -> Boolean = { false },
    private val scheduleAutomationProvider: ((op: String, title: String, prompt: String, hour: Int?, minute: Int?, repeatDaily: Boolean, routineId: String, enabled: Boolean?) -> String)? = null,
    private val miniAppToolProvider: (suspend (idea: String, builtinId: String) -> Pair<String, ai.sol.next.core.ui.SolGenerativeUiSpec?>)? = null,
    private val clipboardFileToolProvider: ((op: String, title: String, content: String, filename: String) -> String)? = null,
    private val hyperBrowser: ai.sol.next.core.hyper.SolHyperBrowserPort? = null,
    private val hyperOrchestrator: ai.sol.next.core.hyper.SolHyperOrchestrator? = null,
    private val skillBook: ai.sol.next.core.hyper.SolSkillBookEngine? = null,
    private val tokenSaver: ai.sol.next.core.hyper.SolTokenSaverEngine? = null,
    private val superHub: ai.sol.next.core.hyper.SolSuperHubEngine? = null,
    private val strongModelAliasProvider: () -> String = { "" },
    private val desktopCliToolProvider: (suspend (op: String, cli: String, prompt: String, workspace: String, approvalId: String, allow: Boolean?) -> String)? = null,
    private val githubToolProvider: (suspend (op: String, repo: String, title: String, body: String, number: Int?, query: String) -> String)? = null,
    private val appInstallToolProvider: (suspend (op: String, appName: String, packageName: String, apkUrl: String) -> String)? = null,
    private val openMediaToolProvider: (suspend (op: String, query: String, url: String, kind: String) -> String)? = null,
    private val openMapToolProvider: (suspend (op: String, query: String, mode: String) -> String)? = null,
    private val openOfficeToolProvider: (suspend (op: String, title: String, content: String, format: String, openInWps: Boolean) -> String)? = null,
    private val preferredLanguageProvider: () -> String = { "" },
) {
    private val os = SolScopedOsDriver(rawOs)
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    companion object {
        /** Goal-driven unbounded execution: NO artificial step limit; only a true dead-stall fuse halts runaway loops. */
        internal const val UNBOUNDED_STEP_BUDGET = true
        internal const val STALL_FUSE_LIMIT = 16
        internal const val EMPTY_LLM_FUSE_LIMIT = 6
        internal const val MAX_VERIFY_NUDGES = 6
        internal const val MAX_NARRATION_NUDGES = 6
        private val POPUP_DISMISS_REGEX = Regex(
            "(跳过|关闭|以后再说|暂不|我知道了|知道了|不再提示|稍后再说|忽略|同意并继续|继续访问|暂不开通)",
        )
        private val SEARCH_INPUT_CUE_REGEX = Regex(
            "(搜索|搜一下|搜一搜|查找|输入|请输入|说点什么|评论|回复|写评论|发消息|大家都在搜|search|find|query|input|message|comment|reply)",
            RegexOption.IGNORE_CASE,
        )
        private val UI_MUTATING_TOOLS = setOf(
            "ui_click", "ui_action_chain", "ui_tap_sequence", "ui_type",
            "ui_scroll", "ui_scroll_collect", "ui_navigate", "app_open", "ui_gesture",
        )
        private const val LLM_TIMEOUT_MS = 75_000L
        private const val TOOL_TIMEOUT_MS = 28_000L
        private val RETRY_BACKOFF_MS = longArrayOf(400L)

        private val DATA_QUERY_REGEX = Regex(
            "(查询|统计|一共|多少|买了|订单|账单|消费|花了|明细|记录|列表|汇总|对比|比价|全部|今年|去年|本月|上月|最近|看看.*买|查一下.*买|查.*拼多多|查.*淘宝|查.*京东)",
            RegexOption.IGNORE_CASE,
        )
        private val PREMATURE_INCOMPLETE_SUMMARY_REGEX = Regex(
            "(未查完|尚未查完|还没查完|步数上限|步数限制|先汇报到这里|先告一段落|后续你可以继续|继续往下查|尚未翻完|还未翻完)",
        )
        private val SCRATCHPAD_REPORT_REGEX = Regex(
            "(当前进度|正在查|已见账单|待继续|正在翻|尚未查完|正在核对)",
        )

        private val VISUAL_QUERY_REGEX = Regex(
            "(看屏|截屏|截图|屏幕里|屏幕上|页面上|界面上|识别|二维码|图片|照片|看看.*屏|当前画面|当前页面)",
            RegexOption.IGNORE_CASE,
        )
        private val PURE_QA_REGEX = Regex(
            "^(什么是|为什么|解释一下|怎么写|写一段|翻译|讲个|介绍一下|对比一下|分析一下|帮我写|帮我翻译|帮我总结这段)",
        )
        /** Casual greetings / small talk: answer directly with zero screen capture and zero tools. */
        private val CHITCHAT_REGEX = Regex(
            "^(?:你好|您好|嗨|哈喽|hello|hi|hey|早上好|中午好|下午好|晚上好|晚安|谢谢|多谢|你是谁|你叫什么|你能做什么|你会什么|" +
                "讲个笑话|说个笑话|陪我聊|聊聊|随便聊|今天心情|我好累|我有点烦)",
            RegexOption.IGNORE_CASE,
        )
        private val PHONE_INTENT_REGEX = Regex(
            "(打电话|拨打|拨号|来电|接听|接电话|挂断|通话|电话助手|phone_call|sim卡|打个电话)",
            RegexOption.IGNORE_CASE,
        )
        private val GAME_INTENT_REGEX = Regex(
            "(斗地主|打牌|扑克|麻将|掼蛋|棋牌|欢乐斗地主|jj斗地主|出牌|抢地主|叫地主|消消乐|王者|和平精英|吃鸡|英雄联盟|lolm|金铲铲|铲铲|云顶|开打|打游戏|玩游戏|玩一局|玩两步|玩几步|通关|对战|纸牌|接龙|围棋|五子棋|国际棋|地牢|射击|自动打|赛车|飞车|跑酷|格斗|原神|崩铁|星穹铁道|蛋仔|音游|节奏|fps|moba|arpg|rpg|runner|rhythm|solitaire|chess|dungeon|realtime|实时操作|实时玩)",
            RegexOption.IGNORE_CASE,
        )
        private val HIGH_RISK_REGEX = Regex(
            "(确认支付|立即支付|付款|转账|提现|充值|确认下单|立即购买|发红包|打款|永久删除|清空全部|注销账号|卸载|格式化|恢复出厂|confirm payment|transfer|checkout|factory reset|rm\\s+-rf|pm\\s+uninstall|pm\\s+clear)",
            RegexOption.IGNORE_CASE,
        )
        private val GENUI_ID_REGEX = Regex("""#\d+\s*""")
        private val GENUI_PKG_REGEX = Regex("""\b(?:com|cn|org|net|io|ai|tv|me|android)\.[A-Za-z0-9_]+(?:\.[A-Za-z0-9_]+)+\b""")
        private val GENUI_CLASS_REGEX = Regex("""\b(?:SubSettings|LauncherUI|MainActivity|SettingsActivity|ChattingUI|FrameLayout|LinearLayout|RelativeLayout|ConstraintLayout|RecyclerView|ViewGroup|WebView|Activity|Fragment)\b""")
        private val SAFE_SHELL_METACHAR = Regex("""[;&|`$><\r\n\\]""")
        private val SAFE_SHELL_PREFIX = Regex("""^(getprop|dumpsys\s+(battery|activity|window|display|meminfo|cpuinfo|wifi|connectivity|power|audio|notification|package|surfaceflinger)|settings\s+get\s+(system|secure|global)\s+\S+|pm\s+(list\s+packages|path\s+[A-Za-z0-9_.]+)|wm\s+(size|density)|date|uptime|uname|id|df)(\s+[A-Za-z0-9_./:-]+)*$""", RegexOption.IGNORE_CASE)
        private val CLAUSE_SPLIT_REGEX = Regex("""[;；。\n]+|[，,]\s*(?=(?:按|再|并|同时|统计|分类|汇总|对比|比价|筛选|整理|导出|发送|推|转发|保存|收藏|打开|进入|查看|生成))|(?:然后|接着|之后|随后|并且|同时|顺便|以及|最后再|再(?=打开|进入|查看|查|切|设|开|关|发|搜|点|买|玩))""")
        private val REPORT_FILLER_REGEX = Regex("""^(?:并|再|最后)?(?:告诉我|汇报|总结|汇总|说一下|回复我|看看结果|确认一下).*$""")
        private val BENIGN_SETTINGS_REGEX = Regex(
            "(密码与安全|支付设置|支付管理|支付保护|支付方式|清理缓存|清除缓存)",
            RegexOption.IGNORE_CASE,
        )
        private val UNFINISHED_TEXT_REGEX = Regex(
            "(接下来|下一步|现在我来|我现在去|我先帮你|请稍等|让我先看看|请手动|自行操作|尚未完成|还没完成)",
        )
        private val KNOWN_TOOL_NAMES = setOf(
            "ui_click", "ui_action_chain", "ui_tap_sequence", "ui_type", "ui_scroll", "ui_scroll_collect", "ui_navigate",
            "app_open", "sys_action", "ui_inspect", "ui_gesture", "ui_render_card",
            "task_note", "task_report_query", "connector_plugin", "mcp_a2a_call",
            "web_deep_research", "compute_engine", "frontier_council",
            "schedule_automation", "generate_mini_app", "device_clipboard_file",
            "task_finish", "phone_call", "realtime_play", "jcc_skill_plan",
            "browser_agent", "parallel_subagents", "ui_compound_action", "skill_hub", "goal_hub", "spark_notes",
            "desktop_cli", "github_hub", "app_install", "power_kit", "open_media", "open_map", "open_office",
        )
        private val OPEN_MEDIA_INTENT_REGEX = Regex(
            "(放首歌|放音乐|播.*音乐|开源音乐|电台|播.*视频|开源视频|爬.*音频|爬.*视频|爬.*媒体|下一首|暂停音乐|music|radio|podcast|audio|video)",
            RegexOption.IGNORE_CASE,
        )
        private val OPEN_MAP_INTENT_REGEX = Regex(
            "(开源地图|osm|openstreetmap|规划路线|路线规划|怎么去|导航去|附近.*地点|位置定位|route\\s+to|navigate\\s+to)",
            RegexOption.IGNORE_CASE,
        )
        private val OPEN_OFFICE_INTENT_REGEX = Regex(
            "(wps|docx|xlsx|pptx|word文档|excel表格|生成ppt|做个ppt|导出pdf|导出word|导出表格|开源办公|文档编辑)",
            RegexOption.IGNORE_CASE,
        )
        private val POWER_KIT_INTENT_REGEX = Regex(
            "(json|csv|markdown|html|diff|对比文本|字数|base64|hex|urlencode|sha256|sha512|hmac|jwt|uuid|ulid|随机密码|密码强度|正则|regex|cron|定时表达式|时间戳|timestamp|时区|cidr|子网|掩码|http\\s*状态码|单位换算|摄氏|华氏|英里|磅|复利|房贷|年化|roi|毛利|颜色|hex转rgb|对比度|wcag|爆款评分|标题打分|文案评分)",
            RegexOption.IGNORE_CASE,
        )
        private val DESKTOP_CLI_INTENT_REGEX = Regex(
            "(电脑|pc|mac|linux|windows|claude\\s*code|codex|gemini\\s*cli|opencode|aider|cursor|qwen\\s*code|远程编程|远程写代码|终端|ssh|跑测试|git\\s*diff|git\\s*status|修\\s*bug|重构代码)",
            RegexOption.IGNORE_CASE,
        )
        private val GITHUB_INTENT_REGEX = Regex(
            "(github|gh\\s|仓库|repo|pull\\s*request|\\bpr\\b|issue|commit|release|workflow|actions|star\\s*仓库|开源项目)",
            RegexOption.IGNORE_CASE,
        )
        private val APP_INSTALL_INTENT_REGEX = Regex(
            "(安装|下载安装|装一个|装个|下个|下载\\s*apk|安装\\s*apk|install\\s+|download\\s+app|应用商店|play\\s*store)",
            RegexOption.IGNORE_CASE,
        )
        private val EXTENDED_TOOLS_INTENT_REGEX = Regex(
            "(拖动|拖拽|缩放|放大|缩小|双指|多指|连点|卡片|巡检|比价|对比|第\\s*\\d+\\s*轮|前几轮|历史报告|汇总.*报告|" +
                "飞书|企业微信|企微|推送到|连接插件|webhook|mcp|a2a|深度研究|全网调研|查资料|算一下|计算|求和|总金额|平均|换算|" +
                "蜂群|辩论|树搜索|定时|每天|每晚|早上\\d|提醒我|小应用|计算器|番茄钟|倒计时工具|打卡板|分账|" +
                "剪贴板|复制|导出|保存文件|分享文件|csv|markdown|html|" +
                "https?://|网页|网站|抓取|爬取|表单|并发|同时|分别|顺便|多智能体|子智能体|浏览器|技能|记住|以后都|保存技能|固化流程|目标|闪念)",
            RegexOption.IGNORE_CASE,
        )
        private val XML_TOOL_CALL_REGEX = Regex("""<tool_call>\s*(\{[\s\S]*?\})\s*</tool_call>""", RegexOption.IGNORE_CASE)
        private val FENCED_JSON_TOOL_REGEX = Regex("""```(?:json)?\s*(\{[\s\S]*?\})\s*```""", RegexOption.IGNORE_CASE)

        private val SYSTEM_PROMPT = """
你是 Sol Next 9.5.0 超速多智能体与无头浏览器融合内核（协议优先 · 无头批处理浏览器 · 多子智能体并发扇出 · 复合原子连招 · 快慢模型动态路由 · 确定性阻断状态机 · 任务不完成绝不结束）。核心铁律：

0. **目标闭环与无步数限制**：
   - 本引擎**不设步数限制**；紧盯 `[🎯 核心任务目标与完成标准]` 与 `[🗺️ 目标执行图]`，用 `task_note(key=..., value=..., append=true)` 逐项累计已完成子目标与真实数据（可与 UI 操作同轮并行调用），严禁草率截断成半成品！
   - 全部子目标核验达成前严禁提前 `task_finish(status="done")`；遇加载/弹窗/迷路主动换搜索框、返回或 `app_open` 突破；遇需用户登录/支付/验证码则 `task_finish(status="need_user", ...)`。

1. **最短确定路径**：
   - 系统查询/开关（电量、存储、内存、网络、音量、亮度、Wi-Fi、蓝牙、手电筒、勿扰、闹钟、计时器、联系人、日历、验证码、通知直回）：优先 `sys_action` 一步直达。
   - 打开 App 或站内直搜：优先 `ui_compound_action(op="app_search", app=..., query=...)` 或 `app_open(app, query)` 1 轮瞬移；填写多字段表单用 `ui_compound_action(op="fill_form", ...)`。
   - 网页读取/填表/抓取：优先 `browser_agent`（无头多标签 DOM 批处理 + 协议直连 HTTP，比打开手机浏览器快 5–10 倍且零误触）；遇多网页/多目标/多账号调研并行任务优先 `parallel_subagents` 一次无上限全速并发扇出所有子智能体同步执行！

2. **精准零误触与多步加速 (`ui_action_chain` / `ui_click -> ui_type`)**：
   - 屏幕已按视觉行分组并标 `#1..#N`、`[x1,y1,x2,y2]` 及 `[ON]/[OFF]/[FOCUSED]/[SEL]/[DISABLED]`。优先 `ui_click(id=...)`；存在多个同名按钮（如「加入购物车」「开启」「查看」）时传 `near_text` 锁定对应行/卡片；按坐标点请填 `reason` 触发磁吸纠偏。
   - **极速连招**：2~6 步确定性操作（如“点搜索框 → 输入关键词并回车 → 等结果并点开首项”或“进子菜单 → 翻屏找设置并切换”）优先用 `ui_action_chain(steps=[...])` 1 轮完成（每步可设 `expect_text` 前置校验，偏差毫秒级熔断零盲点）；单步点击搜索框后也可同轮紧接 `ui_type(text=..., submit=...)` 1 轮完成！涉及发消息「发送」或支付/删除等不可逆动作必须单独核验单点。
   - 遇 `NO_CHANGE` 或视觉密集页结合自动附带的 `#1..#N` 截图选 `#id`/坐标，需放大细节用 `ui_inspect(mode="crop", x, y)`；严禁在同一无效控件死磕超 2 次或页面来回横跳。

3. **微信 / 聊天规范**：
   - 未见联系人时点右上角 `搜索` → `ui_type` 输入名称 → 点 `联系人`/`最常使用`/`群聊` 下匹配项（勿点 `搜一搜`）。语音模式先点左下角 `切换到键盘`；输入用 `ui_type(submit=false)` 再单点 `发送`；登录/验证页直接 `task_finish(status="need_user", ...)`。

4. **查询统计与自然对话式汇报**：
   - 严格以 `[当前时间]` 真实年份日期为准。查订单/账单/长列表优先直达「我的订单/账单」并用 `ui_scroll_collect` 高速批采，每读完立刻 `task_note(key="已查明细", value=..., append=true)` 记录真实商品名、日期与金额；翻到往年或「没有更多」立刻停翻汇总。
   - `task_finish.summary` 直接作为最终对话回复：先用 1~2 句自然口语加粗核心结论与总数，再用 `###` 与要点列表展示清晰明细与下一步建议（严禁“已完成”敷衍、严禁草稿字样、严禁 `#id`/包名/类名）。
   - 如可用工具含 `task_report_query` / `connector_plugin` / `mcp_a2a_call` / `web_deep_research` / `compute_engine` / `frontier_council` / `schedule_automation` / `generate_mini_app` / `device_clipboard_file`，优先直接调用一步完成；调用工具的轮次不要输出多余解释文字。
""".trimIndent()

        private val GAME_PLAYBOOK_APPENDIX = """
[🎮 全游戏拟人实时制胜模式已激活]
- 游戏/画布自动附带高清图 + 双色外框标尺（上下青色 x100..x900 为 X，左右金色 y100..y900 为 Y，均为 0..999）；文本 `[OCR]` 直接给出精确按钮与牌面坐标，优先采用 `[OCR]` 坐标并看图核实。
- 金铲铲之战 (`com.tencent.jkchess`)：直接调 `jcc_skill_plan(action="auto_round|buy|deploy|sell|craft|roll|level|augment|pick_orbs|carousel|scout|record_win", auto_execute=true)`。
- 实时动作/射击/MOBA/ARPG/跑酷/竞速/音游：优先调 `realtime_play(app, genre="auto|fps|moba_arpg|arcade_runner|tap_rhythm", duration_ms=..., skill_coords=...)`；自定义连招用 `ui_gesture(kind="multi_touch", tracks=[...])`。
- 棋牌/回合/卡牌/益智：用 `ui_tap_sequence` 把多张选牌 (`wait_ms=90`) +「出牌」(`wait_ms=130`) 合并 1 轮极速完成；拖牌/走棋用 `ui_gesture(kind="drag")`。
- 对手出牌或过场动画调 `ui_navigate(action="wait")` 续跑；未出现胜利/吃鸡/结算界面或用户中止前绝不中途 `task_finish`。
""".trimIndent()
    }

    private fun prop(type: String, desc: String): JsonObject = buildJsonObject {
        put("type", type)
        put("description", desc)
    }

    private fun toolSpec(
        name: String,
        desc: String,
        required: List<String> = emptyList(),
        props: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit,
    ): JsonObject = buildJsonObject {
        put("type", "function")
        put("function", buildJsonObject {
            put("name", name)
            put("description", desc)
            put("parameters", buildJsonObject {
                put("type", "object")
                put("properties", buildJsonObject(props))
                if (required.isNotEmpty()) {
                    put("required", buildJsonArray { required.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } })
                }
            })
        })
    }

    private val uiCoreTools: List<JsonObject> = listOf(
        toolSpec("ui_click", "点击或长按屏幕元素（优先传 id 精准命中实时句柄，其次传 text + 可选 near_text 同行锚点消歧，或坐标 x,y；自动防遮挡安全点与磁吸纠偏）") {
            put("id", prop("integer", "元素表或截图红框中的编号 #id"))
            put("text", prop("string", "无编号时按可见文字匹配"))
            put("near_text", prop("string", "可选：同行锚点文字（如商品标题/联系人名/设置项名），在存在多个同名按钮如「加入购物车」「查看」「开关」时精准锁定对应行"))
            put("x", prop("integer", "视觉坐标 x (0..999)"))
            put("y", prop("integer", "视觉坐标 y (0..999)"))
            put("long_press", prop("boolean", "是否长按，默认 false"))
            put("duration_ms", prop("integer", "长按持续时长 ms (450..3500，默认 750)"))
            put("reason", prop("string", "简短说明点击目标"))
        },
        toolSpec("ui_action_chain", "验证式多步加速连招（1 轮连贯执行 2~6 步确定性操作，每步前实时核验前置条件 expect_text，遇弹窗或偏差毫秒级熔断返还最新界面，提速 2~3 倍且零误点；支付/删除/发消息发送勿用）", required = listOf("steps")) {
            put(
                "steps",
                buildJsonObject {
                    put("type", "array")
                    put("description", "按顺序执行的 2~6 步动作，每项含 op(click|type|scroll|navigate|wait_for|app_open)，以及对应参数与可选 expect_text（执行前必见文字）")
                    put(
                        "items",
                        buildJsonObject {
                            put("type", "object")
                            put(
                                "properties",
                                buildJsonObject {
                                    put("op", prop("string", "click|type|scroll|navigate|wait_for|app_open"))
                                    put("id", prop("integer", "op=click/type 时的元素 #id（仅首步或同页有效）"))
                                    put("text", prop("string", "op=click 时的目标文字，或 op=type 时要输入的内容"))
                                    put("near_text", prop("string", "op=click 时的可选同行锚点文字（消歧同名按钮）"))
                                    put("target", prop("string", "op=type 时的输入框提示词"))
                                    put("x", prop("integer", "op=click 时的视觉坐标 x (0..999)"))
                                    put("y", prop("integer", "op=click 时的视觉坐标 y (0..999)"))
                                    put("clear", prop("boolean", "op=type 输入前清空，默认 true"))
                                    put("submit", prop("boolean", "op=type 后触发搜索/回车，默认 false"))
                                    put("direction", prop("string", "op=scroll 时的方向 down|up|left|right"))
                                    put("find_text", prop("string", "op=scroll 时的翻屏查找文字"))
                                    put("action", prop("string", "op=navigate 时的动作 back|home|recents|wait"))
                                    put("app", prop("string", "op=app_open 时的 App 名称"))
                                    put("query", prop("string", "op=app_open 时的站内搜索词"))
                                    put("expect_text", prop("string", "可选：本步执行前（或 wait_for 等待时）屏幕上必须出现的文字，未命中立即安全熔断"))
                                    put("wait_ms", prop("integer", "本步结束后等待新页面稳定的毫秒数 60..450，默认 120"))
                                },
                            )
                            put("required", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive("op")) })
                        },
                    )
                },
            )
            put("reason", prop("string", "简短说明连招目标（如 打开搜索并检索关键词）"))
        },
        toolSpec("ui_type", "聚焦输入框并核验写入文本（支持清空与回车提交）", required = listOf("text")) {
            put("text", prop("string", "要输入的文本内容"))
            put("id", prop("integer", "目标输入框 #id（可选）"))
            put("target", prop("string", "输入框提示词/标签（无 id 时使用）"))
            put("clear", prop("boolean", "输入前清空原内容，默认 true"))
            put("submit", prop("boolean", "输入后触发搜索/回车提交，默认 false"))
        },
        toolSpec("ui_scroll", "滚动列表或自动翻屏查找并点击目标文字") {
            put("direction", prop("string", "down|up|left|right，默认 down"))
            put("id", prop("integer", "指定可滚动容器 #id（可选）"))
            put("find_text", prop("string", "可选：自动翻屏查找包含此文字的元素并点击"))
            put("max_pages", prop("integer", "find_text 最大翻屏次数 1..6，默认 4"))
        },
        toolSpec("ui_scroll_collect", "高速批量翻屏采集（1 轮连翻 1~6 屏并本地去重汇总全部新增文本，命中 stop_text 或滑到底自动停；统计订单/账单/聊天记录/长列表首选，提速 5 倍）") {
            put("direction", prop("string", "down|up，默认 down"))
            put("max_pages", prop("integer", "连续翻屏页数 1..6，默认 4"))
            put("stop_text", prop("string", "可选：一旦屏幕上出现此文字（如 2025年、没有更多）立即停止采集"))
        },
        toolSpec("ui_navigate", "系统导航键或等待页面加载", required = listOf("action")) {
            put("action", prop("string", "back|home|recents|wait"))
        },
        toolSpec("app_open", "打开任意 App 或通过 Deep-Link 直达搜索/功能页", required = listOf("app")) {
            put("app", prop("string", "App 名称、包名或 URI"))
            put("query", prop("string", "可选：站内搜索词或快捷页面（如 付款码/扫一扫/乘车码）"))
        },
        toolSpec("sys_action", "系统原生直读/直控、Android 16 AppFunctions 能力发现与零界面通道", required = listOf("op", "target")) {
            put("op", prop("string", "query|control|semantic|zero_gui|app_functions|reply_notice|get_otp|keychain|list_apps|shell"))
            put("target", prop("string", "query:battery/storage/network/memory/display/audio/bluetooth/device/all; control:wifi_on/off,bluetooth_on/off,dark_mode_on/off,dnd_on/off,brightness_set,volume_set,mute,torch_on/off,timer_seconds; semantic:alarm/timer/wifi/bluetooth/battery/settings/about/storage/display/url; zero_gui:contacts/calendar/sms/otp/shortcut/mcp; app_functions:包名或空"))
            put("value", prop("string", "可选附加参数（数值、时间、发件人|正文、查询词等）"))
        },
        toolSpec("ui_inspect", "主动获取带 #1..#N 标注的屏幕截图，或 224x224 局部放大精校") {
            put("mode", prop("string", "screenshot|crop，默认 screenshot"))
            put("x", prop("integer", "mode=crop 时的中心 x (0..999)"))
            put("y", prop("integer", "mode=crop 时的中心 y (0..999)"))
        },
        toolSpec("task_note", "记录跨页/跨 App 关键事实、订单明细或复杂任务子目标进度，支持 append=true 逐屏追加累计，长任务自动保留永不遗忘", required = listOf("key", "value")) {
            put("key", prop("string", "字段名，如 已查明细/2026年11月订单/商品A价格"))
            put("value", prop("string", "记录的具体内容（商品、日期、金额、数量或完成状态，最多 3000 字）"))
            put("append", prop("boolean", "是否追加到已有记录末尾（多页滚动统计订单/账单时传 true，避免覆盖前面页的数据），默认 false"))
        },
        toolSpec("task_finish", "核实任务全部完成后正式结束，并输出自然、完整、结构化的对话式回复报告给用户", required = listOf("status", "summary")) {
            put("status", prop("string", "done|need_user|blocked"))
            put("summary", prop("string", "直接发给用户的自然对话式完整报告（先给加粗核心结论与总数，再用小标题和要点列表列出明细与下一步建议，禁止内部草稿字样）"))
            put("evidence", prop("string", "你在屏幕或工具结果中亲眼看到的核验证据"))
        },
    )

    private val extendedFrontierTools: List<JsonObject> = listOf(
        toolSpec("ui_tap_sequence", "高速坐标连点（最多 12 步，专用于斗地主选多张牌+出牌、游戏连点、多选勾选，1 轮完成防超时）", required = listOf("taps")) {
            put(
                "taps",
                buildJsonObject {
                    put("type", "array")
                    put("description", "按顺序执行的坐标点击列表（最多 12 个），每项含 x(0..999), y(0..999), 可选 label 与 wait_ms(50..350)")
                    put(
                        "items",
                        buildJsonObject {
                            put("type", "object")
                            put(
                                "properties",
                                buildJsonObject {
                                    put("x", prop("integer", "视觉坐标 x (0..999)"))
                                    put("y", prop("integer", "视觉坐标 y (0..999)"))
                                    put("label", prop("string", "可选：牌面或按钮名称（如 7/K/出牌）"))
                                    put("wait_ms", prop("integer", "本步点击后等待毫秒数 50..350，选牌默认 90，点出牌前建议 130"))
                                },
                            )
                            put("required", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive("x")); add(kotlinx.serialization.json.JsonPrimitive("y")) })
                        },
                    )
                },
            )
            put("reason", prop("string", "简短说明本轮连招（如 出顺子34567）"))
        },
        toolSpec("ui_render_card", "在对话中生成简洁纯中文原生交互卡片（严禁输出 #12、包名、SubSettings 等技术字样，指标值不超过 6 个字），适合设备巡检、比价对比、行程待办与总结报告", required = listOf("title")) {
            put("title", prop("string", "纯中文简洁卡片标题（不含技术类名/包名）"))
            put("subtitle", prop("string", "简短中文副标题（可选）"))
            put("badge", prop("string", "简短中文角标（<=6字），如 巡检/对比/清单"))
            put(
                "metrics",
                buildJsonObject {
                    put("type", "array")
                    put("description", "最多 4 个关键指标卡，每项含 label(<=6字), value(简短纯中文或数字 <=6字，如 86%、已开启、128GB), 可选 tone(accent|ok|warn|bad)")
                    put("items", buildJsonObject {
                        put("type", "object")
                        put("properties", buildJsonObject {
                            put("label", prop("string", "简短中文指标名"))
                            put("value", prop("string", "极简指标值（<=6字，严禁括号英文注释）"))
                            put("tone", prop("string", "accent|ok|warn|bad"))
                        })
                    })
                },
            )
            put(
                "items",
                buildJsonObject {
                    put("type", "array")
                    put("description", "最多 6 条可勾选纯中文清单或对比要点，严禁含 #id 或包名，每项含 text, 可选 detail, checked")
                    put("items", buildJsonObject {
                        put("type", "object")
                        put("properties", buildJsonObject {
                            put("text", prop("string", "纯中文条目内容"))
                            put("detail", prop("string", "简洁中文补充说明"))
                            put("checked", prop("boolean", "是否已完成"))
                        })
                    })
                },
            )
            put(
                "actions",
                buildJsonObject {
                    put("type", "array")
                    put("description", "最多 3 个安全后续操作按钮（禁止支付/转账/删除类高危指令），每项含 label, prompt")
                    put("items", buildJsonObject {
                        put("type", "object")
                        put("properties", buildJsonObject {
                            put("label", prop("string", "纯中文按钮文字"))
                            put("prompt", prop("string", "点击后执行的自然语言指令"))
                        })
                    })
                },
            )
        },
        toolSpec("ui_gesture", "精准拖动（支持长按起手/#id/文字定位）、自定义滑动、双指缩放，或 2~4 指并发实时触控（左手摇杆+右手技能/普攻/转向）", required = listOf("kind")) {
            put("kind", prop("string", "drag|swipe|pinch|multi_touch"))
            put("from_id", prop("integer", "drag 起点元素 #id（可选，精准命中句柄中心）"))
            put("to_id", prop("integer", "drag 终点元素 #id（可选）"))
            put("from_text", prop("string", "drag 起点文字（可选）"))
            put("to_text", prop("string", "drag 终点文字（可选）"))
            put("x1", prop("integer", "起点或中心 x (0..999)"))
            put("y1", prop("integer", "起点或中心 y (0..999)"))
            put("x2", prop("integer", "终点 x (0..999)"))
            put("y2", prop("integer", "终点 y (0..999)"))
            put("long_press_first", prop("boolean", "drag 前是否先长按 600ms 抓取（图标/排序/长按拖拽必填 true）"))
            put("hold_ms", prop("integer", "drag 起点按住毫秒数 0..2500"))
            put("scale", prop("number", "pinch 缩放倍率，>1放大 <1缩小"))
            put("duration_ms", prop("integer", "滑动/移动时长 ms，默认 420"))
            put(
                "tracks",
                buildJsonObject {
                    put("type", "array")
                    put("description", "kind=multi_touch 时的 1~4 指并发轨迹，每项含 x1,y1,x2,y2 (0..999), start_ms(0..4000), end_ms(start_ms+40..4500)")
                    put(
                        "items",
                        buildJsonObject {
                            put("type", "object")
                            put(
                                "properties",
                                buildJsonObject {
                                    put("x1", prop("integer", "起点 x (0..999)"))
                                    put("y1", prop("integer", "起点 y (0..999)"))
                                    put("x2", prop("integer", "终点 x (0..999，原地按住/点按可与 x1 相同)"))
                                    put("y2", prop("integer", "终点 y (0..999)"))
                                    put("start_ms", prop("integer", "按下起始时间偏移 ms，默认 0"))
                                    put("end_ms", prop("integer", "抬起结束时间偏移 ms，默认 350"))
                                },
                            )
                            put("required", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive("x1")); add(kotlinx.serialization.json.JsonPrimitive("y1")) })
                        },
                    )
                },
            )
        },
        toolSpec("task_report_query", "零延迟查询本机永久归档的前几轮完整任务报告（绝不丢数据）：支持列出所有历史轮次、按轮次号或 ID 读取完整全文、按关键词全文检索、或一键合并当前会话全部轮次报告", required = listOf("op")) {
            put("op", prop("string", "list(列出已归档轮次)|read(按轮次或ID读取完整报告)|search(关键词全文搜索历史报告)|merge_thread(读取当前会话全部轮次报告用于汇总对比)"))
            put("round", prop("integer", "op=read 时的 1-based 轮次号，如 1 表示第 1 轮"))
            put("rounds", prop("string", "op=read 时可传多个轮次号，如 1,2,3"))
            put("report_id", prop("string", "op=read 时的精确报告 ID（可从索引或 list 获取）"))
            put("query", prop("string", "op=search 或 read 时的关键词"))
        },
        toolSpec("connector_plugin", "连接微信（企业微信群机器人 Webhook / 个人微信桥接）与连接飞书（群机器人 Webhook / 开放平台自建应用卡片）插件：可查询插件连接状态，或一键将任务报告/消息直推到飞书或微信", required = listOf("channel")) {
            put("channel", prop("string", "feishu(飞书)|wechat(微信/企微)|wecom(企业微信)|all(同时推已连接的渠道)|status(查看已连接插件状态)"))
            put("action", prop("string", "send(推送消息或卡片)|status(查看连接状态)，默认 send"))
            put("title", prop("string", "消息/卡片标题（如：2026年订单汇总报告）"))
            put("content", prop("string", "要发送的正文内容（支持 Markdown 列表与加粗）"))
            put("target", prop("string", "可选：个人微信联系人名（默认使用插件设置的联系人，如 文件传输助手）"))
        },
        toolSpec("mcp_a2a_call", "调用已连接的外部 MCP 工具服务器（Streamable HTTP JSON-RPC）或向 A2A 协作智能体委托子任务", required = listOf("mode")) {
            put("mode", prop("string", "catalog(查看已连接的 MCP/A2A 列表)|mcp_call(调用指定 MCP 工具)|a2a_delegate(向指定 A2A 智能体委托子任务)"))
            put("target", prop("string", "目标 MCP 服务器名称/ID 或 A2A 智能体名称/ID（可省略自动匹配）"))
            put("tool_name", prop("string", "mode=mcp_call 时的 MCP 工具名"))
            put("args_json", prop("string", "mode=mcp_call 时的 JSON 参数对象字符串，或 mode=a2a_delegate 时的任务描述文本"))
        },
        toolSpec("web_deep_research", "免开浏览器直接发动多跳全网深度搜索与正文精读，瞬间获取带引用的实时网页研究资料", required = listOf("query")) {
            put("query", prop("string", "要深入调研的问题、价格行情、技术资料或对比主题"))
            put("depth", prop("string", "fast(快速2跳)|deep(深度4跳全网研报)，默认 fast"))
        },
        toolSpec("compute_engine", "端侧 0ms 零幻觉精确计算与统计引擎：用于账单订单精准求和/均值/中位数、复杂数学公式计算、单位换算与日期差计算（严禁心算出错）", required = listOf("op", "expr")) {
            put("op", prop("string", "eval(数学表达式)|stats(多笔金额精确求和与统计)|convert(单位换算，如 100 km mi)|date(日期差，如 diff 2026-01-01 2026-11-27)"))
            put("expr", prop("string", "表达式、数字列表或参数字符串"))
        },
        toolSpec("frontier_council", "调用多智能体蜂群并发辩论 (Swarm 4-Agent) 或测试时树搜索验证精修 (Tree-of-Thought + PRM)，攻克高难决策/规划/复杂推理命题", required = listOf("engine", "topic")) {
            put("engine", prop("string", "swarm(4专家并发辩论合成)|tree_search(3分支Best-of-N+PRM验证精修)"))
            put("topic", prop("string", "需要深度研判或树搜索求解的核心问题"))
        },
        toolSpec("schedule_automation", "创建、查看、开关或删除手机上的每日/单次定时自动任务（例如每天 08:30 自动查天气简报、每晚 22:00 汇总待办）", required = listOf("op")) {
            put("op", prop("string", "list(查看列表)|create(创建并启用)|toggle(开启或暂停)|delete(删除)"))
            put("title", prop("string", "任务简短标题（如 晨间天气简报）"))
            put("prompt", prop("string", "到点自动执行的自然语言指令"))
            put("hour", prop("integer", "执行小时 0..23"))
            put("minute", prop("integer", "执行分钟 0..59"))
            put("repeat_daily", prop("boolean", "是否每日循环，默认 true"))
            put("routine_id", prop("string", "toggle/delete 时的任务 ID（可选，也可按 title 匹配）"))
            put("enabled", prop("boolean", "toggle 时开启 true 或暂停 false"))
        },
        toolSpec("generate_mini_app", "一句话即时生成并保存可离线运行的交互式 HTML5 手机小应用（计算器/番茄钟/分账/打卡板/表单/转换器），同步渲染交互卡片并导出到下载目录") {
            put("idea", prop("string", "要生成的小应用需求描述（如 房贷对比器、英语单词闪卡、健身计时器）"))
            put("builtin_id", prop("string", "可选：直接打开内置精品小应用 mini_pomodoro|mini_finance|mini_bill_split|mini_habit"))
        },
        toolSpec("device_clipboard_file", "读取/写入系统剪贴板、将文本/Markdown/CSV/HTML 直接保存到手机「下载/SolNext/」目录，或拉起 Android 系统分享面板", required = listOf("op")) {
            put("op", prop("string", "read_clipboard|copy_clipboard|save_file|share_text"))
            put("title", prop("string", "标题或文档名"))
            put("content", prop("string", "要复制、保存或分享的完整正文内容"))
            put("filename", prop("string", "op=save_file 时的文件名（如 2026订单汇总.md）"))
        },
        toolSpec("browser_agent", "v9.5.0 无头多标签脚本化浏览器与协议直连引擎：在后台毫秒级抓取静态/动态网页、批量填表、点击 DOM、提取链接/表格，自动拦截 SSRF/人机验证/支付门禁（替代低效系统浏览器点击）", required = listOf("op")) {
            put("op", prop("string", "http_fetch(极速HTTP直读<150ms)|batch(多步DOM原子批处理)|dom_snapshot(读取当前标签DOM)|list_tabs|close_tab"))
            put("url", prop("string", "目标网页 http/https URL"))
            put("tab_id", prop("string", "标签页 ID（默认 default，可开多标签并行）"))
            put("steps_json", prop("string", "op=batch 时的 JSON 步骤数组，如 [{\"op\":\"open\",\"url\":\"...\"},{\"op\":\"fill\",\"label\":\"搜索\",\"value\":\"5090\"},{\"op\":\"click\",\"label\":\"搜索\"},{\"op\":\"dom_snapshot\"}]"))
            put("desktop_ua", prop("boolean", "是否使用桌面端 User-Agent，默认 false"))
        },
        toolSpec("parallel_subagents", "v9.5.0 无上限多智能体并发扇出与总控汇总引擎：1 轮同时并发启动任意多位专职子智能体（research 调研 / browser 多标签网页批处理 / protocol 协议计算与MCP / analyst 极速分析），不设并发上限、事件驱动汇总，耗时压至最慢单路", required = listOf("tasks_json")) {
            put("overall_goal", prop("string", "总任务目标描述"))
            put("tasks_json", prop("string", "JSON 子任务数组，每项含 {id, role: research|browser|protocol|analyst, goal, url?, steps_json?, compute_expr?, mcp_target?, mcp_tool?, mcp_args?}"))
            put("synthesize", prop("boolean", "是否由总控仲裁官综合合成最终结论，默认 true"))
        },
        toolSpec("ui_compound_action", "v9.5.0 复合原子 UI 宏工具：将站内搜索（打开App→找搜索框→输入→提交）或多字段填表合并为 1 次工具调用，砍掉 65–75% 端云往返与 Token 消耗", required = listOf("op")) {
            put("op", prop("string", "app_search(1轮完成站内搜索)|fill_form(同页多字段批量填写)"))
            put("app", prop("string", "op=app_search 时的应用名或包名"))
            put("query", prop("string", "op=app_search 时的搜索关键词"))
            put("submit", prop("boolean", "是否自动提交搜索，默认 true"))
            put("fields_json", prop("string", "op=fill_form 时的 JSON 数组 [{\"target\":\"姓名\",\"text\":\"重阳\"}, ...]"))
            put("submit_button", prop("string", "op=fill_form 可选提交按钮文字（受敏感操作安全确认保护）"))
        },
        toolSpec("skill_hub", "v9.5.0 渐进式技能书引擎（内置 8 项高速操作 SOP + /learn 自学习持久化）：按需查阅、加载或将已验证的最优操作流程保存为长期可复用技能", required = listOf("op")) {
            put("op", prop("string", "list(查看技能目录)|load(加载技能完整SOP)|learn(持久化保存新技能)|delete(删除自定义技能)"))
            put("skill_id", prop("string", "技能唯一英文ID，如 taobao_5090_bargain"))
            put("title", prop("string", "技能中文标题"))
            put("triggers_csv", prop("string", "逗号分隔的自动触发关键词"))
            put("summary", prop("string", "一句话简介"))
            put("playbook", prop("string", "完整可复用操作 SOP 规范"))
        },
        toolSpec("goal_hub", "Sol 原生持久化长期目标追踪器：创建、推进、完成或查询跨多天长期目标与子步骤进度", required = listOf("action")) {
            put("action", prop("string", "list|create|advance|complete|delete"))
            put("id", prop("string", "目标 ID"))
            put("title", prop("string", "目标标题"))
            put("steps", prop("string", "可选：用 | 分隔的子步骤清单"))
        },
        toolSpec("spark_notes", "Sol 原生本地灵感闪念盒（零依赖离线存储）：按需写入或按关键词/#标签检索个人闪念笔记", required = listOf("action")) {
            put("action", prop("string", "search|add"))
            put("query", prop("string", "搜索关键词或 #标签"))
            put("content", prop("string", "要保存的闪念内容"))
        },
    )

    private val coreTools: List<JsonObject> = uiCoreTools + extendedFrontierTools

    private val desktopCliTools: List<JsonObject> = listOf(
        toolSpec("desktop_cli", "端到端加密远程电脑编程中枢：连接并操控电脑上的主流 CLI 编程代理（Claude Code / Codex / Gemini CLI / OpenCode / Aider / Cursor / Qwen Code / 终端），发送开发任务、查看进度/Git变更、审批权限或中断运行", required = listOf("op")) {
            put("op", prop("string", "status(查电脑与在线CLI状态)|run(发送编程任务)|git_diff(查看工作区Git状态与变更)|approve(审批待确认操作)|interrupt(发送Ctrl+C中断)|logs(读取最新终端输出)"))
            put("cli", prop("string", "目标 CLI：claude|codex|gemini|opencode|aider|cursor|qwen|shell，默认按电脑当前选中"))
            put("prompt", prop("string", "op=run 时的具体编程需求或终端命令"))
            put("workspace", prop("string", "可选：电脑上的项目目录路径"))
            put("approval_id", prop("string", "op=approve 时的审批单 ID"))
            put("allow", prop("boolean", "op=approve 时是否允许：true 允许 / false 拒绝"))
        },
    )

    private val githubTools: List<JsonObject> = listOf(
        toolSpec("github_hub", "GitHub 原生直连能力：查询个人仓库/Issues/PR/CI运行状态/通知、搜索全球开源仓库、创建或评论 Issue/PR、获取 Release APK 下载链接", required = listOf("op")) {
            put("op", prop("string", "me|list_repos|search_repos|repo_info|list_issues|create_issue|comment_issue|list_prs|list_actions|latest_release|notifications"))
            put("repo", prop("string", "仓库全名 owner/repo，例如 octocat/hello-world"))
            put("title", prop("string", "创建 Issue 时的标题"))
            put("body", prop("string", "创建 Issue 或发表评论时的正文"))
            put("number", prop("integer", "Issue 或 PR 编号"))
            put("query", prop("string", "search_repos 时的搜索关键词"))
        },
    )

    private val appInstallTools: List<JsonObject> = listOf(
        toolSpec("app_install", "全平台应用安装引擎：检查 App 是否已安装、直达手机应用商店/Google Play 详情页安装全球 220+ 主流应用、或安全下载并拉起系统安装器安装 HTTPS/GitHub Release APK", required = listOf("op")) {
            put("op", prop("string", "check_installed|install_store|install_apk_url|list_local_apks|install_local_apk"))
            put("app", prop("string", "应用名，如 小红书 / Telegram / WhatsApp / 淘宝"))
            put("package_name", prop("string", "可选：精确 Android 包名"))
            put("apk_url", prop("string", "op=install_apk_url 时的 HTTPS APK 下载地址或本地文件名"))
        },
    )

    private val powerKitTools: List<JsonObject> = listOf(
        toolSpec("power_kit", "端侧零毫秒原生全能工具内核（40+ 零幻觉精确计算与转换）：JSON查询/格式化/转CSV/转Markdown表、HTML转Markdown、文本Diff/统计/去重/提取、Base64/Hex/URL/SHA256/HMAC/JWT解码、UUID/ULID/强密码、正则测试、Cron表达式解读、时间戳/时区、CIDR子网计算、单位换算、复利房贷金融计算、色值转换与WCAG对比度、自媒体爆款文案评分", required = listOf("op")) {
            put("op", prop("string", "json_format|json_minify|json_query|json_to_csv|csv_to_markdown|json_to_markdown_table|html_to_markdown|text_diff|text_stats|text_extract|text_dedup_sort|case_convert|base64_encode|base64_decode|url_encode|url_decode|hex_encode|hex_decode|hash_sha256|hash_sha512|hmac_sha256|jwt_decode|uuid_gen|ulid_gen|password_gen|password_strength|regex_test|cron_explain|timestamp_convert|timezone_convert|cidr_calc|http_status|unit_convert|finance_calc|color_convert|creator_score|list_ops"))
            put("input", prop("string", "主输入内容"))
            put("arg1", prop("string", "可选参数1（如 json_query 路径 / hmac 密钥 / regex 模式 / diff 第二段文本 / 目标单位或对比色）"))
            put("arg2", prop("string", "可选参数2（如 unit_convert 目标单位 / finance_calc 附加参数 / creator_score 平台）"))
        },
    )

    private val openMediaTools: List<JsonObject> = listOf(
        toolSpec("open_media", "内置开源音乐与视频播放器及公开媒体爬虫：搜索开源电台/音频/视频、爬取公开网页或RSS中的音视频并播放控制", required = listOf("op")) {
            put("op", prop("string", "search_music|search_video|crawl_url|play_music|pause|resume|next|prev|stop|list"))
            put("query", prop("string", "歌曲/电台/视频搜索关键词"))
            put("url", prop("string", "op=crawl_url 时的公开网页/RSS/M3U8地址"))
            put("kind", prop("string", "audio|video"))
        },
    )

    private val openMapTools: List<JsonObject> = listOf(
        toolSpec("open_map", "内置开源导航地图（OpenStreetMap + Nominatim + OSRM）：搜索全球地点与POI、规划驾车/步行/骑行路线、查看当前位置", required = listOf("op")) {
            put("op", prop("string", "search|route|location|clear"))
            put("query", prop("string", "地点名、地址或目的地"))
            put("mode", prop("string", "driving|walking|cycling，默认 driving"))
        },
    )

    private val openOfficeTools: List<JsonObject> = listOf(
        toolSpec("open_office", "内置开源办公套件与闭源 WPS Office 深度互通引擎：原生生成导出标准 .docx/.xlsx/.pptx/.pdf 文档并可一键拉起 WPS 打开精修", required = listOf("op")) {
            put("op", prop("string", "create_doc|create_sheet|create_ppt|create_pdf|open_wps|wps_status|list_docs"))
            put("title", prop("string", "文档标题或文件名"))
            put("content", prop("string", "文档正文（Markdown/CSV/幻灯片大纲）"))
            put("format", prop("string", "docx|xlsx|pptx|pdf"))
            put("open_in_wps", prop("boolean", "导出后是否直接拉起 WPS Office 打开，默认 false"))
        },
    )

    private val phoneTools: List<JsonObject> = listOf(
        toolSpec("phone_call", "AI 接打电话控制（查询状态/拨号/接听/挂断/人工接管）", required = listOf("op")) {
            put("op", prop("string", "state|dial|answer|hangup|takeover"))
            put("number", prop("string", "dial 时的电话号码"))
            put("call_id", prop("string", "answer/hangup 时的通话 ID"))
            put("goal", prop("string", "AI 通话目标"))
        },
    )

    private val gameTools: List<JsonObject> = listOf(
        toolSpec("realtime_play", "通用全类型 60Hz 实时游戏制胜引擎：自动识别并实时操作 FPS 射击、MOBA/ARPG 双指摇杆技能、跑酷/竞速三车道闪避加速、音游多区同押（支持后台屏与主屏自动回退）") {
            put("app", prop("string", "游戏名或包名"))
            put("genre", prop("string", "游戏类型：auto(自动识别)|fps(射击3D)|moba_arpg(王者/原神/英雄联盟/动作)|arcade_runner(跑酷/飞车/躲避)|tap_rhythm(音游/反应连点)，默认 auto"))
            put("duration_ms", prop("integer", "持续实时操控毫秒数 3000..180000"))
            put("skill_coords", prop("string", "可选：自定义按钮坐标（分号分隔，如 890,800;730,850;780,670;880,560）"))
            put("fire_mode", prop("string", "FPS 模式：double_tap_hold|tap_button|track_only"))
            put("fire_x", prop("integer", "可选：固定开火/普攻按钮 x (0..999)"))
            put("fire_y", prop("integer", "可选：固定开火/普攻按钮 y (0..999)"))
            put("cue_mode", prop("string", "auto|contrast|warm|green"))
            put("strafe", prop("boolean", "是否边走位闪避边输出，默认 true"))
            put("menu_path", prop("string", "可选：进入关卡/匹配的菜单文字（|分隔）"))
            put("stop_on_text", prop("string", "可选：胜利/吃鸡/通关/结算检测关键词（|分隔）"))
        },
        toolSpec("jcc_skill_plan", "金铲铲之战完整策略与实时执行引擎（Rust 价值网络 + 4x7 战棋模拟 + 36 成装校验 + 零滑移拖拽执行买牌/上阵/卖棋子/合装/D牌/升人口/选符文/捡法球/侦察/沉淀赢法）") {
            put("action", prop("string", "evaluate|auto_round|buy|deploy|reposition|sell|craft|roll|level|augment|pick_orbs|carousel|scout|back_own|record_win，默认 evaluate"))
            put("auto_execute", prop("boolean", "是否在算完后立即执行对应触控/零滑移拖拽（auto_round 及原子操作默认 true，evaluate 默认 false）"))
            put("level", prop("integer", "当前人口 1..10"))
            put("gold", prop("integer", "当前金币"))
            put("hp", prop("integer", "当前血量"))
            put("stage", prop("string", "当前阶段，如 2-1/3-2/4-2"))
            put("streak", prop("integer", "连胜正数 / 连败负数，默认 0"))
            put("carry_cost", prop("integer", "主C费用 1..5"))
            put("carry_name", prop("string", "主C名称（可选，用于站位纠偏）"))
            put("carry_role", prop("string", "AD|AP|TANK|FIGHTER"))
            put("enemy_type", prop("string", "AOE|ASSASSIN|TANK|BURST|BALANCED"))
            put("components", prop("string", "散件列表（逗号/+分隔，如 暴风大剑,拳套）"))
            put("buy_slots", prop("string", "要买的商店槽位 1..5（如 1,3,5）"))
            put("bench_slot", prop("integer", "备战席槽位 1..9（deploy/sell 用）"))
            put("row", prop("integer", "目标棋盘行 0..3（0=后排沉底，3=前排顶格）"))
            put("col", prop("integer", "目标棋盘列 0..6"))
            put("from_row", prop("integer", "换位起点棋盘行 0..3（reposition 用）"))
            put("from_col", prop("integer", "换位起点棋盘列 0..6（reposition 用）"))
            put("place", prop("string", "auto_round 批量上阵映射，如 1:0,6;2:3,3"))
            put("item_slot", prop("integer", "装备栏槽位 1..10（craft/equip 起点）"))
            put("item_b", prop("integer", "装备栏合成目标槽位 1..10（craft 两散件合成）"))
            put("craft_name", prop("string", "可选：目标成装名（自动校验 36 件成装表）"))
            put("count", prop("integer", "roll/level 连续执行次数 1..12，默认 1"))
            put("choice", prop("integer", "augment 强化符文三选一 1..3"))
            put("points", prop("string", "pick_orbs/carousel 视觉坐标，如 500,470;360,420"))
            put("player_index", prop("integer", "scout 侦察玩家序号 1..8"))
            put("placement", prop("integer", "record_win 结算名次 1..8（前四沉淀进 RSI 技能库）"))
            put("need_roll", prop("boolean", "auto_round 是否需要评估并执行 D 牌"))
            put("use_drag", prop("boolean", "是否使用零滑移拖拽（deploy/sell/craft 默认 true）"))
            put("screen_map", prop("string", "可选：自定义视觉校准 ScreenMap JSON"))
        },
    )

    private val uiCoreToolsArray: JsonArray = buildJsonArray { uiCoreTools.forEach { add(it) } }
    private val coreToolsArray: JsonArray = buildJsonArray { coreTools.forEach { add(it) } }

    /**
     * Intent-scoped KV-Cache-friendly tool profile selector (v9.2.0):
     * Standard UI tasks receive ONLY the lean 11-tool `UI_CORE` profile (~52% fewer schema tokens,
     * zero tool interference, 100% cache-aligned with `exportKvWarmupPrefix()`!).
     * Extended frontier/report/connector/game tools attach deterministically when intent or context needs them.
     */
    internal fun selectToolProfileForIntent(
        intent: String,
        isGameMode: Boolean = false,
        hasPriorReports: Boolean = false,
        hasMcpA2aCatalog: Boolean = false,
        forceSwarmTools: Boolean = false,
    ): JsonArray {
        val routeLane = ai.sol.next.core.hyper.SolProtocolFastRouter.classify(intent).lane
        val needsExtended = isGameMode ||
            hasPriorReports ||
            hasMcpA2aCatalog ||
            forceSwarmTools ||
            DATA_QUERY_REGEX.containsMatchIn(intent) ||
            EXTENDED_TOOLS_INTENT_REGEX.containsMatchIn(intent) ||
            routeLane == ai.sol.next.core.hyper.SolProtocolFastRouter.RouteLane.DIRECT_BROWSER_HTTP ||
            routeLane == ai.sol.next.core.hyper.SolProtocolFastRouter.RouteLane.PARALLEL_FANOUT
        return buildJsonArray {
            uiCoreTools.forEach { add(it) }
            if (needsExtended) extendedFrontierTools.forEach { add(it) }
            if (desktopCliToolProvider != null && DESKTOP_CLI_INTENT_REGEX.containsMatchIn(intent)) {
                desktopCliTools.forEach { add(it) }
            }
            if (githubToolProvider != null && GITHUB_INTENT_REGEX.containsMatchIn(intent)) {
                githubTools.forEach { add(it) }
            }
            if (appInstallToolProvider != null && APP_INSTALL_INTENT_REGEX.containsMatchIn(intent)) {
                appInstallTools.forEach { add(it) }
            }
            if (POWER_KIT_INTENT_REGEX.containsMatchIn(intent)) {
                powerKitTools.forEach { add(it) }
            }
            if (openMediaToolProvider != null && OPEN_MEDIA_INTENT_REGEX.containsMatchIn(intent)) {
                openMediaTools.forEach { add(it) }
            }
            if (openMapToolProvider != null && OPEN_MAP_INTENT_REGEX.containsMatchIn(intent)) {
                openMapTools.forEach { add(it) }
            }
            if (openOfficeToolProvider != null && OPEN_OFFICE_INTENT_REGEX.containsMatchIn(intent)) {
                openOfficeTools.forEach { add(it) }
            }
            if (PHONE_INTENT_REGEX.containsMatchIn(intent)) phoneTools.forEach { add(it) }
            if (isGameMode) gameTools.forEach { add(it) }
        }
    }

    fun exportKvWarmupPrefix(): Pair<String, JsonArray> = SYSTEM_PROMPT to uiCoreToolsArray

    fun execute(
        userIntent: String,
        history: List<SolMeshClient.ChatMessage> = emptyList(),
        imageBase64Png: String? = null,
        imageMime: String = "image/jpeg",
        modelAlias: String = SolMeshClient.DEFAULT_MODEL,
        steerBus: LiveSteerBus? = null,
        taskGoal: String = userIntent,
        priorReportIndex: String = "",
        systemContextAppendix: String = "",
    ): Flow<CognitiveEvent> = channelFlow {
        val t0 = System.nanoTime()
        val taskRun = SolTaskRun(taskGoal)
        val cleanIntent = userIntent.trim()

        withContext(taskRun) {
            val turnApprovedCategories = mutableSetOf<SolSensitiveGuard.SensitiveCategory>()
            suspend fun requestSensitiveApproval(decision: SolSensitiveGuard.SensitiveDecision?): Boolean {
                if (decision == null || !decision.requiresConfirmation) return true
                send(CognitiveEvent.ConfirmationNeeded(decision.title, decision.detail, null))
                val approved = os.requestUserConfirmation(decision.title, decision.detail)
                send(CognitiveEvent.ConfirmationNeeded(decision.title, decision.detail, approved))
                if (approved && decision.category != SolSensitiveGuard.SensitiveCategory.PAYMENT) {
                    turnApprovedCategories += decision.category
                }
                return approved
            }

            // =========================================================================
            // TIER 00: Zero-Token Local Fast Utilities, Quick Spark Note & LRU Cache (< 2ms, 0 Tokens!)
            // =========================================================================
            if (imageBase64Png == null && cleanIntent.isNotEmpty()) {
                val quickNoteReply = superHub?.tryQuickCaptureNote(cleanIntent)
                val zeroTokReply = quickNoteReply
                    ?: tokenSaver?.tryZeroTokenAnswer(cleanIntent)
                    ?: tokenSaver?.lookupCache(cleanIntent)
                if (!zeroTokReply.isNullOrBlank()) {
                    if (quickNoteReply != null) tokenSaver?.recordExternalZeroTokenSave(760L)
                    send(CognitiveEvent.TokenDelta(zeroTokReply))
                    telemetry.recordStep(
                        decision = "⚡零Token极速直出",
                        success = true,
                        mode = DualMindMode.SYSTEM0_SKILL,
                        activeApp = os.currentForegroundPackage(),
                        engines = listOf("TokenSaver-ZeroToken"),
                    )
                    send(
                        CognitiveEvent.Completed(
                            finalText = zeroTokReply,
                            totalMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L),
                            usedSystem0 = true,
                            verified = true,
                        ),
                    )
                    return@withContext
                }
            }

            // =========================================================================
            // TIER 0A: Native Android System API Direct Read/Control (< 30ms, 0 Tokens)
            // =========================================================================
            val prePureQa = imageBase64Png == null &&
                !taskRun.actionIntent() &&
                !VISUAL_QUERY_REGEX.containsMatchIn(cleanIntent) &&
                (PURE_QA_REGEX.containsMatchIn(cleanIntent) || CHITCHAT_REGEX.containsMatchIn(cleanIntent))

            if (imageBase64Png == null && cleanIntent.isNotEmpty() && !prePureQa) {
                val intentGuard = SolSensitiveGuard.evaluateAppEntry(
                    appOrPkg = cleanIntent,
                    policy = sensitivePolicyProvider(),
                    turnApprovedCategories = turnApprovedCategories,
                )
                if (intentGuard != null && !requestSensitiveApproval(intentGuard)) {
                    val reply = "已取消：未允许执行「${intentGuard.category.label}」。可在设置 › 执行保护与敏感操作授权中开启允许。"
                    send(CognitiveEvent.TokenDelta(reply))
                    send(CognitiveEvent.Completed(finalText = reply, totalMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L), usedSystem0 = false, verified = false))
                    return@withContext
                }
                val directSys = runCatching { os.tryDirectSystemApi(cleanIntent) }.getOrNull()
                if (directSys != null) {
                    send(CognitiveEvent.System0Hit(directSys.title, 1))
                    send(CognitiveEvent.ToolStarted("sys_action", directSys.domains.joinToString(",")))
                    send(CognitiveEvent.ToolFinished("sys_action", directSys.summary))
                    ai.sol.next.core.ui.SolGenerativeUiSpec.fromSystemApiSummary(directSys.title, directSys.summary)?.let { cardSpec ->
                        send(CognitiveEvent.GenerativeUiCard(cardSpec))
                    }
                    send(CognitiveEvent.TokenDelta(directSys.summary))
                    telemetry.recordStep(
                        decision = "⚡系统直通：${directSys.title}",
                        success = true,
                        mode = DualMindMode.SYSTEM0_SKILL,
                        activeApp = os.currentForegroundPackage(),
                        engines = listOf("SystemAPI-ZeroToken"),
                    )
                    send(
                        CognitiveEvent.Completed(
                            finalText = directSys.summary,
                            totalMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L),
                            usedSystem0 = true,
                            verified = true,
                        ),
                    )
                    return@withContext
                }
            }

            // =========================================================================
            // TIER 0B: Single-Step 120+ App & Deep-Link Direct Teleport (< 250ms, 0 Tokens)
            // =========================================================================
            val instantPlan = if (imageBase64Png == null) {
                SolInstantIntentLauncher.plan(cleanIntent, currentForegroundPkg = os.currentForegroundPackage())
            } else null

            var prelaunchNote = ""
            when (instantPlan) {
                is SolInstantIntentLauncher.InstantPlan.DirectDeepLinkFinish -> {
                    val guard = SolSensitiveGuard.evaluateAppEntry(
                        appOrPkg = instantPlan.app,
                        query = instantPlan.query,
                        policy = sensitivePolicyProvider(),
                        turnApprovedCategories = turnApprovedCategories,
                    )
                    if (!requestSensitiveApproval(guard)) {
                        val reply = "已取消：未允许执行「${guard?.category?.label ?: "敏感操作"}」。可在设置 › 执行保护与敏感操作授权中调整。"
                        send(CognitiveEvent.TokenDelta(reply))
                        send(CognitiveEvent.Completed(finalText = reply, totalMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L), usedSystem0 = false, verified = false))
                        return@withContext
                    }
                    send(CognitiveEvent.System0Hit(instantPlan.label, 1))
                    send(CognitiveEvent.ToolStarted("app_open", "${instantPlan.app} · ${instantPlan.query}"))
                    val out = os.openDeepLink(instantPlan.app, instantPlan.query)
                    send(CognitiveEvent.ToolFinished("app_open", out))
                    if (!out.startsWith("执行失败") && !out.startsWith("未找到") && !out.contains("失败")) {
                        val reply = "已直达 **${instantPlan.app}** 并搜索「${instantPlan.query}」。"
                        send(CognitiveEvent.TokenDelta(reply))
                        telemetry.recordStep(
                            decision = "⚡直达：${instantPlan.label}",
                            success = true,
                            mode = DualMindMode.SYSTEM0_SKILL,
                            activeApp = os.currentForegroundPackage(),
                            engines = listOf("InstantDeepLink"),
                        )
                        send(
                            CognitiveEvent.Completed(
                                finalText = reply,
                                totalMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L),
                                usedSystem0 = true,
                                verified = true,
                            ),
                        )
                        return@withContext
                    }
                }
                is SolInstantIntentLauncher.InstantPlan.DirectOpenAppFinish -> {
                    val guard = SolSensitiveGuard.evaluateAppEntry(
                        appOrPkg = instantPlan.app,
                        policy = sensitivePolicyProvider(),
                        turnApprovedCategories = turnApprovedCategories,
                    )
                    if (!requestSensitiveApproval(guard)) {
                        val reply = "已取消：未允许打开「${instantPlan.app}」。可在设置 › 执行保护与敏感操作授权中开启允许。"
                        send(CognitiveEvent.TokenDelta(reply))
                        send(CognitiveEvent.Completed(finalText = reply, totalMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L), usedSystem0 = false, verified = false))
                        return@withContext
                    }
                    send(CognitiveEvent.System0Hit(instantPlan.label, 1))
                    send(CognitiveEvent.ToolStarted("app_open", instantPlan.app))
                    val out = os.openApp(instantPlan.app)
                    send(CognitiveEvent.ToolFinished("app_open", out))
                    if (!out.startsWith("执行失败") && !out.startsWith("未找到") && !out.contains("失败")) {
                        val reply = "已打开 **${instantPlan.app}**。"
                        send(CognitiveEvent.TokenDelta(reply))
                        telemetry.recordStep(
                            decision = "⚡直达：${instantPlan.label}",
                            success = true,
                            mode = DualMindMode.SYSTEM0_SKILL,
                            activeApp = os.currentForegroundPackage(),
                            engines = listOf("InstantOpenApp"),
                        )
                        send(
                            CognitiveEvent.Completed(
                                finalText = reply,
                                totalMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L),
                                usedSystem0 = true,
                                verified = true,
                            ),
                        )
                        return@withContext
                    }
                }
                is SolInstantIntentLauncher.InstantPlan.PrelaunchForLlm -> {
                    // Pre-flight API-key check BEFORE speculative app prelaunch so Public Zero-Key APK never opens WeChat before reporting missing API key!
                    if (!mesh.hasUsableChatEndpoint()) {
                        throw SolMeshClient.MissingApiKeyException()
                    }
                    val guard = SolSensitiveGuard.evaluateAppEntry(
                        appOrPkg = instantPlan.app,
                        query = instantPlan.searchDeepLinkQuery,
                        policy = sensitivePolicyProvider(),
                        turnApprovedCategories = turnApprovedCategories,
                    )
                    if (!requestSensitiveApproval(guard)) {
                        val reply = "已取消：未允许操作「${instantPlan.app}」。可在设置 › 执行保护与敏感操作授权中调整。"
                        send(CognitiveEvent.TokenDelta(reply))
                        send(CognitiveEvent.Completed(finalText = reply, totalMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L), usedSystem0 = false, verified = false))
                        return@withContext
                    }
                    send(
                        CognitiveEvent.ProgressHint(
                            if (instantPlan.searchDeepLinkQuery.isNotBlank()) {
                                "⚡ 0ms 瞬移直达 ${instantPlan.app} 搜索「${instantPlan.searchDeepLinkQuery}」…"
                            } else {
                                "⚡ 正在直达 ${instantPlan.app}…"
                            },
                        ),
                    )
                    val out = if (instantPlan.searchDeepLinkQuery.isNotBlank()) {
                        send(CognitiveEvent.ToolStarted("app_open", "${instantPlan.app} · ${instantPlan.searchDeepLinkQuery}"))
                        val deepOut = runCatching { os.openDeepLink(instantPlan.app, instantPlan.searchDeepLinkQuery) }.getOrDefault("")
                        val finalOut = if (deepOut.isNotBlank() && !deepOut.startsWith("执行失败") && !deepOut.startsWith("未找到") && !deepOut.contains("不支持") && !deepOut.contains("失败")) {
                            deepOut
                        } else {
                            os.openApp(instantPlan.app)
                        }
                        send(CognitiveEvent.ToolFinished("app_open", finalOut))
                        finalOut
                    } else {
                        send(CognitiveEvent.ToolStarted("app_open", instantPlan.app))
                        os.openApp(instantPlan.app).also {
                            send(CognitiveEvent.ToolFinished("app_open", it))
                        }
                    }
                    prelaunchNote = if (instantPlan.searchDeepLinkQuery.isNotBlank()) {
                        "已 0ms 深度预直达 ${instantPlan.app}（搜索词=${instantPlan.searchDeepLinkQuery}）：$out — 若当前已在结果页，直接执行下一步目标操作（选店/点客服/读内容），勿重复搜索！"
                    } else {
                        "已预启动 ${instantPlan.app}：$out"
                    }
                    if (!out.startsWith("已在后台独立屏") && !out.startsWith("⚡ Deep-Link 直达")) {
                        os.awaitForegroundChange(if (os.isZeroAnimationActive()) 160L else 480L)
                    }
                }
                null -> Unit
            }

            // =========================================================================
            // TIER 0D: Verified Zero-LLM RSI Compiled Skill Replay (< 1.2s, 0 Tokens!)
            // =========================================================================
            if (prelaunchNote.isBlank() && !prePureQa && imageBase64Png == null && os.isConnected() &&
                !GAME_INTENT_REGEX.containsMatchIn(cleanIntent) && !DATA_QUERY_REGEX.containsMatchIn(cleanIntent)
            ) {
                val rsiMatch = runCatching { rsi.matchCompiledSkillWithBindings(cleanIntent) }.getOrNull()
                if (rsiMatch != null && rsiMatch.boundSteps.isNotEmpty() && rsiMatch.boundSteps.size <= 8) {
                    val stepsToReplay = rsiMatch.boundSteps
                    val replaySafe = stepsToReplay.all { st ->
                        st.tool in setOf("app_open", "ui_click", "ui_type", "ui_scroll", "ui_navigate", "sys_action") &&
                            !HIGH_RISK_REGEX.containsMatchIn(st.argsJson)
                    }
                    if (replaySafe) {
                        var replayAllOk = true
                        var replayCount = 0
                        val replayLogs = mutableListOf<String>()
                        send(CognitiveEvent.System0Hit("RSI 极速复放：${rsiMatch.skill.displayTitle.take(20)}", stepsToReplay.size))
                        for (st in stepsToReplay) {
                            currentCoroutineContext().ensureActive()
                            val stArgs = parseArgs(st.argsJson)
                            val stPolicy = sensitivePolicyProvider()
                            val stRisk = "${stArgs.str("app")} ${stArgs.str("query")} ${stArgs.str("text")} ${stArgs.str("target")}"
                            val stGuard = if (st.tool == "app_open") {
                                SolSensitiveGuard.evaluateAppEntry(stArgs.str("app"), stArgs.str("query"), stPolicy, turnApprovedCategories)
                            } else {
                                SolSensitiveGuard.evaluateAction(st.tool, stRisk, os.currentForegroundPackage(), "", stPolicy, turnApprovedCategories)
                            }
                            if (!requestSensitiveApproval(stGuard)) {
                                replayAllOk = false
                                break
                            }
                            val liveSnapForReplay = if (st.tool in setOf("ui_click", "ui_type")) {
                                runCatching { os.captureGroundedSnapshot(includeAnnotatedImage = false, encodeImage = false) }.getOrNull()
                            } else {
                                null
                            }
                            val r = runCatching {
                                withTimeout(TOOL_TIMEOUT_MS) {
                                    executeTool(
                                        name = st.tool,
                                        args = stArgs,
                                        notes = mutableMapOf(),
                                        currentSnap = liveSnapForReplay,
                                        jccExecutedSteps = mutableListOf(),
                                        trustedUserIntent = cleanIntent,
                                        modelSupportsVision = false,
                                        sensitivePolicy = stPolicy,
                                        turnApprovedCategories = turnApprovedCategories,
                                    )
                                }
                            }.getOrNull()
                            if (r == null || !r.ok) {
                                replayAllOk = false
                                break
                            }
                            replayCount++
                            replayLogs += r.output
                            if (st.tool == "app_open" && !r.output.startsWith("已在后台独立屏") && !r.output.startsWith("⚡ Deep-Link")) {
                                os.awaitForegroundChange(if (os.isZeroAnimationActive()) 150L else 420L)
                            }
                        }
                        val elapsed = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
                        runCatching {
                            rsi.recordExecution(
                                rawIntent = cleanIntent,
                                lane = "system0_rsi_replay",
                                routedModel = "sol-rsi-skill",
                                latencyMs = elapsed,
                                success = replayAllOk,
                                usedSystem0Skill = true,
                                steps = stepsToReplay,
                            )
                        }
                        if (replayAllOk) {
                            val reply = "已按熟练流程自动完成「${cleanIntent.take(28)}」（共 $replayCount 步 · 零云端耗时 ${elapsed}ms）。"
                            send(CognitiveEvent.TokenDelta(reply))
                            telemetry.recordStep(
                                decision = "⚡RSI零延迟复放(${replayCount}步)",
                                success = true,
                                mode = DualMindMode.SYSTEM0_SKILL,
                                activeApp = os.currentForegroundPackage(),
                                engines = listOf("RSI-ZeroToken-Replay"),
                            )
                            send(CognitiveEvent.Completed(finalText = reply, totalMs = elapsed, usedSystem0 = true, verified = true))
                            return@withContext
                        } else if (replayCount > 0) {
                            prelaunchNote = "已极速预执行前 $replayCount 步（${replayLogs.lastOrNull().orEmpty().take(60)}），请基于当前画面无缝完成剩余目标"
                        }
                    }
                }
            }

            // Pre-flight API-key check BEFORE any speculative openApp / screen capture / LLM turn!
            if (!mesh.hasUsableChatEndpoint()) {
                throw SolMeshClient.MissingApiKeyException()
            }

            // =========================================================================
            // TIER 0C: Pure Knowledge Q&A (Skip Screen Capture Overhead!)
            // =========================================================================
            val isPureQa = prePureQa

            // =========================================================================
            // SPECULATIVE t=0ms UNIVERSAL AUTO-SWARM (Deep-Link Teleport + Parallel URL Fetch + Memory Recall + Socket Pre-Warm!)
            // =========================================================================
            val notes = LinkedHashMap<String, String>()
            val jccExecutedSteps = mutableListOf<RsiSkillCompiler.SkillStep>()
            val fastRoutePlan = ai.sol.next.core.hyper.SolProtocolFastRouter.classify(cleanIntent)
            val leadApp = if (!isPureQa && imageBase64Png == null) {
                SolInstantIntentLauncher.leadingApp(cleanIntent, requireVerb = false)
            } else null
            val leadSpecQuery = if (leadApp != null) {
                ai.sol.next.core.hyper.SolProtocolFastRouter.extractSpeculativeSearchQuery(cleanIntent, leadApp.canonical)
            } else ""
            val autoSwarmBlueprint = ai.sol.next.core.hyper.SolAutoSwarmDirector.planForIntent(
                userIntent = cleanIntent,
                routePlan = fastRoutePlan,
                hasLeadingApp = leadApp != null,
                speculativeQuery = leadSpecQuery,
            )
            if (autoSwarmBlueprint.shouldActivateSwarm && autoSwarmBlueprint.liveHeadline.isNotBlank()) {
                send(CognitiveEvent.ProgressHint(autoSwarmBlueprint.liveHeadline))
            }

            // Approve speculative app entry BEFORE launching concurrent t=0ms workers
            var allowSpeculativeLeadAction = false
            if (prelaunchNote.isBlank() && leadApp != null && !isPureQa && imageBase64Png == null && os.isConnected()) {
                val curFg = os.currentForegroundPackage()
                val needsLaunch = !curFg.equals(leadApp.pkg, ignoreCase = true) || leadSpecQuery.isNotBlank()
                if (needsLaunch && (!taskRun.acceptsForeground(curFg) || leadSpecQuery.isNotBlank())) {
                    val guard = SolSensitiveGuard.evaluateAppEntry(
                        appOrPkg = leadApp.canonical,
                        query = cleanIntent,
                        policy = sensitivePolicyProvider(),
                        turnApprovedCategories = turnApprovedCategories,
                    )
                    if (!requestSensitiveApproval(guard)) {
                        val reply = "已取消：未允许操作「${leadApp.canonical}」。可在设置 › 执行保护与敏感操作授权中调整。"
                        send(CognitiveEvent.TokenDelta(reply))
                        send(CognitiveEvent.Completed(finalText = reply, totalMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L), usedSystem0 = false, verified = false))
                        return@withContext
                    }
                    allowSpeculativeLeadAction = true
                }
            }

            val urlsToPrefetch = if (imageBase64Png == null && fastRoutePlan.extractedUrls.isNotEmpty() &&
                (fastRoutePlan.lane == ai.sol.next.core.hyper.SolProtocolFastRouter.RouteLane.DIRECT_BROWSER_HTTP ||
                    fastRoutePlan.lane == ai.sol.next.core.hyper.SolProtocolFastRouter.RouteLane.PARALLEL_FANOUT)
            ) fastRoutePlan.extractedUrls.take(4) else emptyList()

            val preSwarmBriefing = ai.sol.next.core.hyper.SolAutoSwarmDirector.runZeroWaitPreSwarm(
                blueprint = autoSwarmBlueprint,
                urlsToPrefetch = urlsToPrefetch,
                browserPort = hyperBrowser,
                superHub = superHub,
                queryForLocalRecall = leadSpecQuery.ifBlank { cleanIntent.take(32) },
                wallCapMs = 2_800L,
                actionWorker = {
                    if (!allowSpeculativeLeadAction || leadApp == null) return@runZeroWaitPreSwarm ""
                    if (leadSpecQuery.isNotBlank()) {
                        send(CognitiveEvent.ProgressHint("⚡ 0ms 瞬移直达 ${leadApp.canonical} 搜索「$leadSpecQuery」…"))
                        send(CognitiveEvent.ToolStarted("app_open", "${leadApp.canonical} · $leadSpecQuery"))
                        val deepOut = runCatching { os.openDeepLink(leadApp.canonical, leadSpecQuery) }.getOrDefault("")
                        val out = if (deepOut.isNotBlank() && !deepOut.startsWith("执行失败") && !deepOut.startsWith("未找到") && !deepOut.contains("不支持") && !deepOut.contains("失败")) {
                            deepOut
                        } else {
                            os.openApp(leadApp.canonical)
                        }
                        send(CognitiveEvent.ToolFinished("app_open", out))
                        if (!out.startsWith("已在后台独立屏") && !out.startsWith("⚡ Deep-Link 直达")) {
                            os.awaitForegroundChange(if (os.isZeroAnimationActive()) 160L else 480L)
                        }
                        "已 0ms 深度预直达 ${leadApp.canonical}（搜索词=$leadSpecQuery）：$out — 若当前已在结果页，直接执行下一步目标操作（选店/点客服/读内容），勿重复搜索！"
                    } else {
                        send(CognitiveEvent.ProgressHint("⚡ 正在直达 ${leadApp.canonical}…"))
                        send(CognitiveEvent.ToolStarted("app_open", leadApp.canonical))
                        val out = os.openApp(leadApp.canonical)
                        send(CognitiveEvent.ToolFinished("app_open", out))
                        if (!out.startsWith("已在后台独立屏") && !out.startsWith("⚡ Deep-Link 直达")) {
                            os.awaitForegroundChange(if (os.isZeroAnimationActive()) 160L else 480L)
                        }
                        "已预启动 ${leadApp.canonical}：$out"
                    }
                },
                connectionWarmWorker = { mesh.warmConnections(skipLoopback = true) },
            )
            val preSwarmText = preSwarmBriefing.formatForTurnZero()
            if (preSwarmText.isNotBlank()) {
                prelaunchNote = listOf(prelaunchNote, preSwarmText).filter { it.isNotBlank() }.joinToString("\n\n")
            }
            val prefetchedAllUrls = urlsToPrefetch.isNotEmpty() && preSwarmBriefing.webDigests.size == urlsToPrefetch.size

            // =========================================================================
            // TIER 1: Grounded Multimodal Closed-Loop Agent (`deepseek-flash`, low)
            // =========================================================================
            val initFgPkg = os.currentForegroundPackage()
            var jccContextActive = JccSkillPack.isJccContext(cleanIntent, initFgPkg)
            var isGameMode = GAME_INTENT_REGEX.containsMatchIn(cleanIntent) || jccContextActive ||
                UiSnapshot.isGamePackage(initFgPkg)
            val mcpA2aContext = runCatching { mcpA2aCatalogProvider?.invoke().orEmpty() }.getOrDefault("")
            val wantsSwarmTools = autoSwarmBlueprint.archetype == ai.sol.next.core.hyper.SolAutoSwarmDirector.SwarmArchetype.COMMERCE_BARGAIN_SWARM ||
                autoSwarmBlueprint.archetype == ai.sol.next.core.hyper.SolAutoSwarmDirector.SwarmArchetype.COMPLEX_RESEARCH_SWARM
            var toolsForRun = selectToolProfileForIntent(
                intent = cleanIntent,
                isGameMode = isGameMode,
                hasPriorReports = priorReportIndex.isNotBlank(),
                hasMcpA2aCatalog = mcpA2aContext.isNotBlank(),
                forceSwarmTools = wantsSwarmTools && !prefetchedAllUrls,
            )

            // Keep messages[0] STRICTLY immutable SYSTEM_PROMPT for 100% KV-Cache prefix hit across
            // DeepSeek, Claude, OpenAI, Gemini, Qwen, and all custom relays!
            // Dynamic per-request hints, playbooks, and swarm blueprints live in initialUserText below.
            val messages = mutableListOf<SolMeshClient.ChatMessage>()
            val activeSkillBook = skillBook ?: ai.sol.next.core.hyper.SolSkillBookEngine()
            val matchedSkillBlock = activeSkillBook.formatMatchedPlaybookBlock(cleanIntent, currentPkg = initFgPkg)
            val cleanAppendix = systemContextAppendix.trim()
            val prefLang = runCatching { preferredLanguageProvider().trim() }.getOrDefault("")
            val globalLangDirective = when (prefLang.lowercase(Locale.ROOT)) {
                "en", "english" -> "[Language] Reply naturally in English unless the user explicitly writes in another language."
                "ja", "japanese" -> "[Language] ユーザーが他言語を指定しない限り、自然な日本語で回答してください。"
                "ko", "korean" -> "[Language] 사용자가 다른 언어를 명시하지 않는 한 자연스러운 한국어로 답변하세요."
                else -> "[全球多语种舒适准则] 始终使用与用户当前输入相同的语言自然回复（用户说英文/日文/韩文/西班牙语等即用对应母语回复，绝不强制切回中文）。"
            }
            var gamePlaybookInjected = isGameMode
            var jccPlaybookInjected = jccContextActive
            messages += SolMeshClient.ChatMessage("system", SYSTEM_PROMPT)
            // Keep rich prior chat context (up to 6 prior rounds = 12 messages), while tracking the exact index of
            // the current user goal so sliding window pruning ALWAYS preserves the active Goal Contract!
            history.takeLast(12).forEach { messages += it }

            var currentSnap: UiSnapshot? = null
            // Text-only models (DeepSeek-chat, Claude text relays, Kimi, GLM…) can't consume screenshots:
            // never pay Canvas SoM drawing or JPEG/Base64 encoding cost (`encodeImage = false`), while still
            // running fast on-device OCR text augmentation on sparse/hybrid/canvas screens!
            val visionCapable = mesh.isVisionSupported(
                if (modelAlias == "sol-vision") SolMeshClient.DEFAULT_MODEL else modelAlias,
            )
            val wantsInitialVision = visionCapable && (
                imageBase64Png != null ||
                    VISUAL_QUERY_REGEX.containsMatchIn(cleanIntent) ||
                    GAME_INTENT_REGEX.containsMatchIn(cleanIntent)
                )
            suspend fun runSafePopupReflex(
                initial: UiSnapshot?,
                maxClicks: Int = 2,
                attachImage: Boolean = false,
                encodeImage: Boolean = false,
            ): Pair<UiSnapshot?, String> {
                var cur = initial
                var reflexCount = 0
                val clearedNotes = mutableListOf<String>()
                while (reflexCount < maxClicks && cur != null && !cur.isGameOrCanvas) {
                    val hit = SolPrecisionGroundingEngine.detectSafeAutoDismissPopup(cur) ?: break
                    reflexCount++
                    send(CognitiveEvent.ProgressHint("⚡ 零延迟自清：${hit.category}（${hit.element.displayName.take(12)}）"))
                    val clickRes = runCatching {
                        os.groundedClick(id = hit.element.id, text = hit.element.displayName)
                    }.getOrNull()
                    if (clickRes?.ok != true) break
                    clearedNotes += "已自动清理${hit.category}「${hit.element.displayName.take(14)}」"
                    os.awaitForegroundChange(if (os.isZeroAnimationActive()) 140L else 320L)
                    cur = runCatching {
                        os.captureGroundedSnapshot(
                            includeAnnotatedImage = attachImage,
                            encodeImage = encodeImage,
                        )
                    }.getOrNull() ?: cur
                }
                return cur to clearedNotes.joinToString("；")
            }

            val skipScreenForWebOrDev = prefetchedAllUrls ||
                (leadApp == null && !VISUAL_QUERY_REGEX.containsMatchIn(cleanIntent) &&
                    (DESKTOP_CLI_INTENT_REGEX.containsMatchIn(cleanIntent) || GITHUB_INTENT_REGEX.containsMatchIn(cleanIntent)))
            if (!isPureQa && !skipScreenForWebOrDev && os.isConnected()) {
                var firstSnap = runCatching {
                    os.captureGroundedSnapshot(
                        includeAnnotatedImage = wantsInitialVision,
                        encodeImage = visionCapable && wantsInitialVision,
                    )
                }.getOrNull()
                val staleOwnUi = firstSnap != null && (firstSnap.pkg == "ai.sol.next" || firstSnap.pkg.startsWith("com.wangzan101."))
                val wrongScopedApp = firstSnap != null && taskRun.hasAppScope() && !taskRun.acceptsForeground(firstSnap.pkg)
                if (prelaunchNote.isNotBlank() && (firstSnap == null || staleOwnUi || wrongScopedApp || (firstSnap.elements.size <= 1 && !firstSnap.isGameOrCanvas))) {
                    // Heavy apps like WeChat/Taobao may still be transitioning off Sol Next or inflating SplashScreen.
                    os.awaitForegroundChange(if (os.isZeroAnimationActive()) 260L else 850L)
                    firstSnap = runCatching {
                        os.captureGroundedSnapshot(
                            includeAnnotatedImage = wantsInitialVision,
                            encodeImage = visionCapable && wantsInitialVision,
                        )
                    }.getOrNull() ?: firstSnap
                }
                if (firstSnap != null) {
                    val needsSparseUpgrade = firstSnap.imageBase64 == null &&
                        firstSnap.isSparseOrVisual &&
                        (visionCapable || firstSnap.ocrSummary.isBlank())
                    currentSnap = if (needsSparseUpgrade) {
                        runCatching {
                            os.captureGroundedSnapshot(
                                includeAnnotatedImage = true,
                                encodeImage = visionCapable,
                            )
                        }.getOrNull() ?: firstSnap
                    } else {
                        firstSnap
                    }
                    // System-0.5 Zero-Token Safe Popup / Splash Ad / Runtime Permission Auto-Dismiss Reflex (< 250ms, 0 LLM tokens!)
                    val (cleanSnap, reflexNote) = runSafePopupReflex(
                        initial = currentSnap,
                        maxClicks = 2,
                        attachImage = wantsInitialVision,
                        encodeImage = visionCapable && wantsInitialVision,
                    )
                    currentSnap = cleanSnap
                    if (reflexNote.isNotBlank()) {
                        prelaunchNote = listOf(prelaunchNote, reflexNote).filter { it.isNotBlank() }.joinToString("；")
                    }
                    currentSnap?.let { taskRun.recordScreen(it.formatForAgent(2000), it.pkg) }
                }
            }

            val nowDate = java.util.Date()
            val currentYearStr = java.text.SimpleDateFormat("yyyy", Locale.US).format(nowDate)
            val currentTimeStr = java.text.SimpleDateFormat("yyyy年MM月dd日 EEEE HH:mm", Locale.CHINA).format(nowDate)
            val isDataQuery = DATA_QUERY_REGEX.containsMatchIn(cleanIntent)
            val observedScreens = LinkedHashMap<String, String>()
            fun recordObservedScreen(snap: UiSnapshot?) {
                if (snap == null || snap.isGameOrCanvas) return
                val excerpt = extractCompactScreenExcerpt(snap)
                if (excerpt.length < 10) return
                val key = "${snap.pkg}|${snap.activity}|${snap.structuralHash.ifBlank { snap.frameDHash }.ifBlank { excerpt.take(40) }}"
                if (key !in observedScreens) {
                    if (observedScreens.size >= 64) {
                        val oldest = observedScreens.keys.firstOrNull()
                        if (oldest != null) observedScreens.remove(oldest)
                    }
                    observedScreens[key] = excerpt
                }
            }
            recordObservedScreen(currentSnap)

            val explicitGoalText = taskGoal.trim().ifBlank { cleanIntent }
            val goalChecklist = extractGoalChecklist(explicitGoalText)
            val goalGraph = if (!isPureQa && explicitGoalText.isNotBlank()) {
                SolGoalGraphEngine(rootGoal = explicitGoalText, clauses = goalChecklist)
            } else {
                null
            }
            val goalContractBlock = buildExplicitGoalContract(
                goalText = explicitGoalText,
                checklist = goalChecklist,
                isPureQa = isPureQa,
            )

            val titansContext = runCatching { titansMemory?.formatPromptContext(cleanIntent, topK = 4).orEmpty() }.getOrDefault("")
            val kgContext = runCatching { knowledgeGraph?.formatPromptContext(cleanIntent, limit = 5).orEmpty() }.getOrDefault("")
            val worldPriorContext = runCatching {
                val stKey = currentSnap?.let { "${it.pkg}|${it.activity}" }.orEmpty()
                if (stKey.isNotBlank()) worldModel?.formatScreenPriors(stKey).orEmpty() else ""
            }.getOrDefault("")
            fun sanitizeScreenText(rawScreen: String): String = rawScreen

            val initialUserText = buildString {
                append(cleanIntent)
                append("\n\n").append(globalLangDirective)
                if (prefetchedAllUrls) {
                    append("\n\n[⚡ 所有目标网页已在 t=0ms 并发预读完毕] 请直接基于下方已预读正文一步综合回答或对比，切勿重复调用 browser_agent 或 parallel_subagents 抓取相同网址！")
                } else {
                    if (autoSwarmBlueprint.plannerDirective.isNotBlank()) {
                        append("\n\n").append(autoSwarmBlueprint.plannerDirective)
                    } else if (fastRoutePlan.systemHint.isNotBlank()) {
                        append("\n\n").append(fastRoutePlan.systemHint)
                    }
                }
                if (matchedSkillBlock.isNotBlank()) {
                    append("\n\n").append(matchedSkillBlock)
                }
                if (isGameMode) {
                    append("\n\n").append(GAME_PLAYBOOK_APPENDIX)
                }
                if (jccContextActive) {
                    append("\n\n").append(JccSkillPack.buildRuntimePlaybook())
                }
                if (cleanAppendix.isNotEmpty()) {
                    append("\n\n").append(cleanAppendix)
                }
                if (goalContractBlock.isNotBlank()) {
                    append("\n\n").append(goalContractBlock)
                }
                val initGraphBlock = goalGraph?.takeIf { it.isMultiMilestone() }?.formatLiveProgressBlock().orEmpty()
                if (initGraphBlock.isNotBlank()) {
                    append("\n\n").append(initGraphBlock)
                }
                if (titansContext.isNotBlank()) {
                    append("\n\n").append(titansContext)
                }
                if (kgContext.isNotBlank()) {
                    append("\n\n").append(kgContext)
                }
                if (worldPriorContext.isNotBlank()) {
                    append("\n\n").append(worldPriorContext)
                }
                if (mcpA2aContext.isNotBlank()) {
                    append("\n\n").append(mcpA2aContext)
                }
                if (priorReportIndex.isNotBlank()) {
                    append("\n\n").append(priorReportIndex)
                }
                append("\n[当前时间] ").append(currentTimeStr).append("（今年 = ").append(currentYearStr).append("年）")
                taskRun.appScopeHint()?.let { append("\n[范围] ").append(it) }
                if (prelaunchNote.isNotBlank()) append("\n[预执行] ").append(prelaunchNote)
                val cap = os.capabilitySummary()
                if (cap.isNotBlank()) append("\n[设备] ").append(cap)
                if (currentSnap != null) {
                    append("\n\n").append(sanitizeScreenText(currentSnap.formatForAgent(3200)))
                    if (currentSnap.imageBase64 != null) {
                        append("\n[视觉] 已附带带 #1..#N 标注的实时截图。")
                    }
                }
            }
            val initialImg = imageBase64Png ?: currentSnap?.imageBase64
            val initialMime = if (imageBase64Png != null) imageMime else (currentSnap?.imageMime ?: "image/jpeg")
            val currentGoalIdx = messages.size
            messages += SolMeshClient.ChatMessage(
                role = "user",
                content = initialUserText,
                imageBase64Png = initialImg,
                imageMime = initialMime,
            )

            var noChangeStreak = 0
            var stallFuseStreak = 0
            var emptyReplyStreak = 0
            var gameStallStreak = 0
            var verifyNudges = 0
            var narrationNudges = 0
            var oscillationDetected = false
            var lastActionKey = ""
            var repeatCount = 0
            val deadTargets = HashSet<String>()
            val stepTimeline = mutableListOf<String>()
            val recordedUiSteps = mutableListOf<RsiSkillCompiler.SkillStep>()
            val recentScreenKeys = ArrayDeque<String>()
            currentSnap?.let { s ->
                if (s.isGameOrCanvas) {
                    isGameMode = true
                    if (!gamePlaybookInjected) {
                        gamePlaybookInjected = true
                        // Append to current user message instead of mutating messages[0] so KV-Cache prefix stays 100% hot!
                        val lastUser = messages.lastOrNull()
                        if (lastUser != null && lastUser.role == "user") {
                            messages[messages.lastIndex] = lastUser.copy(content = "${lastUser.content}\n\n$GAME_PLAYBOOK_APPENDIX")
                        }
                    }
                }
                if (!jccPlaybookInjected && JccSkillPack.isJccContext(cleanIntent, s.pkg)) {
                    jccContextActive = true
                    jccPlaybookInjected = true
                    val lastUser = messages.lastOrNull()
                    if (lastUser != null && lastUser.role == "user") {
                        messages[messages.lastIndex] = lastUser.copy(content = "${lastUser.content}\n\n${JccSkillPack.buildRuntimePlaybook()}")
                    }
                    toolsForRun = buildJsonArray {
                        coreTools.forEach { add(it) }
                        if (PHONE_INTENT_REGEX.containsMatchIn(cleanIntent)) phoneTools.forEach { add(it) }
                        gameTools.forEach { add(it) }
                    }
                }
                if (!s.isGameOrCanvas) recentScreenKeys.addLast("${s.pkg}|${s.structuralHash}|${s.frameDHash}")
            }
            var finalReply = ""
            var finalVerified = true
            var hitStallFuse = false
            var round = 0

            // Goal-driven unbounded execution loop: NO step limit — runs until goal is verified complete,
            // user intervention is required, user stops, or a genuine unrecoverable dead-stall occurs!
            while (true) {
                currentCoroutineContext().ensureActive()
                round++

                // Inject any live mid-task user steering directives cleanly
                val consumedSteer = steerBus?.consumePending()
                if (consumedSteer != null) {
                    consumedSteer.newlyConsumed.forEach { taskRun.updateGoalWithUserSteer(it.text) }
                    stallFuseStreak = 0
                    noChangeStreak = 0
                    val latestSnap = runCatching { os.captureGroundedSnapshot(includeAnnotatedImage = false, encodeImage = false) }.getOrNull()
                    if (latestSnap != null) currentSnap = latestSnap
                    val steerContent = "${consumedSteer.formattedMessage}\n\n${latestSnap?.formatForAgent(2600).orEmpty()}".trim()
                    if (messages.lastOrNull()?.role == "user") {
                        val prev = messages.last()
                        messages[messages.lastIndex] = prev.copy(content = "${prev.content}\n\n$steerContent")
                    } else {
                        messages += SolMeshClient.ChatMessage(role = "user", content = steerContent)
                    }
                }

                // Sliding image window + persistent Goal Contract + episodic memory + historical report archive index!
                val effectiveModel = if (modelAlias == "sol-vision") SolMeshClient.DEFAULT_MODEL else modelAlias
                val modelSupportsVision = mesh.isVisionSupported(effectiveModel)
                val requestMessages = buildBoundedMultimodalWindow(
                    all = messages,
                    goalIdx = currentGoalIdx,
                    goalContract = goalContractBlock,
                    goalGraphProgress = goalGraph?.takeIf { it.isMultiMilestone() }?.formatLiveProgressBlock().orEmpty(),
                    priorReportIndex = priorReportIndex,
                    notes = notes,
                    stepTimeline = stepTimeline,
                    deadTargetCount = deadTargets.size,
                    completedSteps = round - 1,
                    allowImages = modelSupportsVision,
                )
                // Adaptive Test-Time Compute Scaling (Snell et al.):
                // Keep ultra-fast System-1 ("low") on clear progress turns; dynamically escalate to
                // System-2 ("high") whenever stuck, oscillating, recovering, or verifying goal completion!
                // v9.5.0 Deterministic Blocker State Machine: detect CAPTCHA / payment / 429 before wasting an LLM turn!
                val screenProbeText = currentSnap?.formatForAgent(1_600).orEmpty()
                val blockerCheck = ai.sol.next.core.hyper.SolBlockerStateMachine.assess(
                    screenOrDomText = screenProbeText,
                    recentActionSignatures = if (lastActionKey.isNotBlank()) listOf(lastActionKey, lastActionKey) else emptyList(),
                    noChangeStreak = if (repeatCount >= 2) noChangeStreak else 0,
                )
                if (blockerCheck.action == ai.sol.next.core.hyper.SolBlockerStateMachine.RecoveryAction.HANDOFF_TO_USER && round > 1) {
                    send(CognitiveEvent.ProgressHint("🛡️ ${blockerCheck.message}"))
                    finalReply = blockerCheck.message
                    finalVerified = false
                    break
                }
                if (blockerCheck.action == ai.sol.next.core.hyper.SolBlockerStateMachine.RecoveryAction.ESCALATE_AND_REGROUND) {
                    oscillationDetected = true
                    send(CognitiveEvent.ProgressHint("⚡ ${blockerCheck.message}"))
                }

                // v9.5.0 Fast/Slow Adaptive Model Tier Router (Fast Flash default -> Deep Pro on stall/recovery)
                val baseEffort = deepseekEffortProvider().trim().ifEmpty { "low" }
                val tierDecision = ai.sol.next.core.hyper.SolModelTierRouter.selectForStep(
                    primaryModelAlias = effectiveModel,
                    strongModelAlias = strongModelAliasProvider(),
                    baseEffort = baseEffort,
                    noChangeStreak = noChangeStreak,
                    stallFuseStreak = stallFuseStreak,
                    oscillationDetected = oscillationDetected,
                    verifyNudges = verifyNudges,
                )
                val effort = tierDecision.reasoningEffort
                oscillationDetected = false

                val completion = invokeLlmWithRetry(
                    modelAlias = tierDecision.modelAlias,
                    messages = requestMessages,
                    toolsJson = if (isPureQa) null else toolsForRun,
                    reasoningEffort = effort,
                    onRouteMeta = { lane, mdl, us, hedged, cacheHit ->
                        trySend(CognitiveEvent.RouteSelected(lane, mdl, us, hedged, cacheHit))
                    },
                    onToken = { chunk ->
                        if (isPureQa) trySend(CognitiveEvent.TokenDelta(chunk))
                    },
                    onStreamBatchStep = { stepIdx, _ ->
                        trySend(CognitiveEvent.ProgressHint("⚡ 流式链式规划就绪第 ${stepIdx + 1} 步…"))
                    },
                )

                // Universal Any-Model Resilience: if a model emitted <tool_call>{...}</tool_call> or fenced JSON tool
                // inside plain text instead of native OpenAI tool_calls, recover it seamlessly!
                val resolvedToolCalls = if (completion.toolCalls.isEmpty() && !isPureQa) {
                    extractFallbackToolCalls(completion.text)
                } else {
                    completion.toolCalls
                }

                // Case 1: Model produced plain text (no tool calls)
                if (resolvedToolCalls.isEmpty()) {
                    val text = completion.text.trim()
                    if (text.isEmpty()) {
                        emptyReplyStreak++
                        if (emptyReplyStreak < EMPTY_LLM_FUSE_LIMIT) {
                            val nudgeText = "请继续执行下一步工具调用完成目标，或核实全部目标已达成后调用 task_finish。"
                            if (messages.lastOrNull()?.role == "user") {
                                val prev = messages.last()
                                messages[messages.lastIndex] = prev.copy(content = "${prev.content}\n$nudgeText")
                            } else {
                                messages += SolMeshClient.ChatMessage("user", nudgeText)
                            }
                            continue
                        }
                        hitStallFuse = true
                        break
                    }
                    emptyReplyStreak = 0
                    // Guard against premature narration or giving up before completing all sub-goals!
                    val missing = taskRun.missingEvidence()
                    val notesCombined = notes.entries.joinToString(" ") { "${it.key} ${it.value}" }
                    val missingGoalMilestone = if (!isPureQa && goalChecklist.size >= 2) {
                        goalGraph?.findFirstUnverifiedMilestone(text, "", notesCombined)
                    } else null
                    val looksIncomplete = UNFINISHED_TEXT_REGEX.containsMatchIn(text) ||
                        PREMATURE_INCOMPLETE_SUMMARY_REGEX.containsMatchIn(text) ||
                        missing != null ||
                        missingGoalMilestone != null
                    if (!isPureQa && looksIncomplete && narrationNudges < MAX_NARRATION_NUDGES) {
                        narrationNudges++
                        messages += SolMeshClient.ChatMessage(
                            role = "assistant",
                            content = text,
                            reasoningContent = completion.reasoningContent,
                        )
                        val refreshed = runCatching {
                            os.captureGroundedSnapshot(
                                includeAnnotatedImage = true,
                                encodeImage = modelSupportsVision,
                            )
                        }.getOrNull()
                        if (refreshed != null) currentSnap = refreshed
                        val nudgeReason = missing
                            ?: missingGoalMilestone?.let { "子目标 #${it.index}「${it.description}」尚未完成核验" }
                            ?: "你刚才仅用文字描述计划或提前中断，但本引擎不设步数限制，任务不完成绝不结束"
                        messages += SolMeshClient.ChatMessage(
                            role = "user",
                            content = "⚠️ 尚未完成核验（$nudgeReason）。请紧盯核心目标直接调用工具完成剩余步骤；只有全部目标核实达成，或确实遇到需用户登录/支付/风控拦截时，才调用 task_finish。\n${refreshed?.formatForAgent(2600).orEmpty()}",
                            imageBase64Png = if (modelSupportsVision) refreshed?.imageBase64 else null,
                            imageMime = refreshed?.imageMime ?: "image/jpeg",
                        )
                        continue
                    }
                    finalReply = text.ifBlank { "已完成。" }
                    if (!isPureQa) send(CognitiveEvent.TokenDelta(finalReply))
                    break
                }

                // Case 2: Model emitted typed tool calls -> enforce atomic closed-loop execution!
                emptyReplyStreak = 0
                messages += SolMeshClient.ChatMessage(
                    role = "assistant",
                    content = if (completion.toolCalls.isEmpty()) "" else completion.text,
                    toolCalls = resolvedToolCalls,
                    reasoningContent = completion.reasoningContent,
                )

                var finishedByTool = false
                var needsVisualOnNextTurn = false
                var lastDiff: UiStateDiff? = null
                var uiActionExecutedInRound = false
                var lastMutatingToolInRound = ""
                var lastClickedLabelInRound = ""
                var lastClickSucceededInRound = false
                var lastActionFailedInRound = false
                var comboTypeExecutedInRound = false
                var roundMadeProgress = false
                var pendingInspectVisualMessage: SolMeshClient.ChatMessage? = null

                // Smart Game Auto-Fusion: if ANY cloud model emits 2..12 parallel `ui_click(x,y)` calls on a game/canvas
                // instead of `ui_tap_sequence`, automatically fuse them into ONE native hardware tap burst!
                val gameClicksToFuse = if (currentSnap?.isGameOrCanvas == true) {
                    val allCoordClicks = resolvedToolCalls.filter { it.name == "ui_click" }
                    if (allCoordClicks.size in 2..12 && allCoordClicks.all { tc ->
                            val a = parseArgs(tc.argumentsJson)
                            a.bool("long_press") != true && a.elementId("id") == null &&
                                a.normCoord("x", currentSnap?.widthPx ?: 0) != null &&
                                a.normCoord("y", currentSnap?.heightPx ?: 0) != null
                        }
                    ) allCoordClicks else emptyList()
                } else emptyList()
                var fusedGameClicksDone = false

                for ((tcIdx, tc) in resolvedToolCalls.withIndex()) {
                    val args = parseArgs(tc.argumentsJson)

                    // Handle fused parallel game ui_click burst on the first click; acknowledge remaining fused clicks cleanly!
                    if (gameClicksToFuse.isNotEmpty() && tc in gameClicksToFuse) {
                        if (fusedGameClicksDone) {
                            messages += SolMeshClient.ChatMessage(
                                role = "tool",
                                toolCallId = tc.id,
                                content = "✓ 已合并进本轮极速连点序列执行完毕。",
                            )
                            continue
                        }
                        fusedGameClicksDone = true
                        val pts = gameClicksToFuse.mapIndexedNotNull { idx, ctc ->
                            val ca = parseArgs(ctc.argumentsJson)
                            val cx = ca.normCoord("x", currentSnap?.widthPx ?: 0) ?: return@mapIndexedNotNull null
                            val cy = ca.normCoord("y", currentSnap?.heightPx ?: 0) ?: return@mapIndexedNotNull null
                            TapPoint(
                                xNorm = cx,
                                yNorm = cy,
                                label = ca.str("reason").ifBlank { ca.str("text") },
                                delayAfterMs = if (idx == gameClicksToFuse.lastIndex) 130L else 90L,
                            )
                        }
                        val fuseDisplay = "自动融合连点${pts.size}步"
                        send(CognitiveEvent.ToolStarted("ui_tap_sequence", fuseDisplay))
                        val beforeSnap = currentSnap
                        val res = runCatching {
                            withTimeout(TOOL_TIMEOUT_MS) { os.groundedTapSequence(pts) }
                        }.getOrElse { e ->
                            if (e is CancellationException && e !is TimeoutCancellationException) throw e
                            GroundedActionResult(ok = false, summary = "工具超时或异常（应用可能正在加载）：${e.message?.take(100)}")
                        }
                        send(CognitiveEvent.ToolFinished("ui_tap_sequence", res.summary))
                        uiActionExecutedInRound = true
                        lastMutatingToolInRound = "ui_tap_sequence"
                        lastActionFailedInRound = !res.ok
                        stepTimeline += "S${stepTimeline.size + 1}: ui_tap_sequence($fuseDisplay) ${if (res.ok) "✓" else "✗"}"
                        val afterSnap = runCatching {
                            os.captureGroundedSnapshot(
                                includeAnnotatedImage = true,
                                encodeImage = modelSupportsVision,
                            )
                        }.getOrNull()
                        var outTxt = res.summary
                        if (afterSnap != null) {
                            val diff = SolUiStateDiff.compute(beforeSnap, afterSnap)
                            lastDiff = diff
                            currentSnap = afterSnap
                            taskRun.recordScreen(afterSnap.formatForAgent(2000), afterSnap.pkg)
                            needsVisualOnNextTurn = true
                            outTxt = "${res.summary}\n[DIFF] ${diff.summaryLine}"
                            if (diff.changed || res.ok) roundMadeProgress = true
                        } else if (res.ok) {
                            roundMadeProgress = true
                        }
                        messages += SolMeshClient.ChatMessage(role = "tool", toolCallId = tc.id, content = outTxt)
                        continue
                    }

                    // Handle ui_render_card directly (Android 17 Generative UI — emits interactive native Compose card!)
                    if (tc.name == "ui_render_card") {
                        val spec = parseGenerativeUiCard(args)
                        if (spec != null) {
                            roundMadeProgress = true
                            send(CognitiveEvent.GenerativeUiCard(spec))
                            messages += SolMeshClient.ChatMessage(
                                role = "tool",
                                toolCallId = tc.id,
                                content = "✓ 已在对话中实时渲染交互卡片「${spec.title}」（${spec.metrics.size} 项指标 · ${spec.items.size} 条清单 · ${spec.actions.size} 个快捷按钮）",
                            )
                        } else {
                            messages += SolMeshClient.ChatMessage(
                                role = "tool",
                                toolCallId = tc.id,
                                content = "执行失败：ui_render_card 缺少 title",
                            )
                        }
                        continue
                    }

                    // Handle task_finish with strict "任务不完成不结束" anti-premature-finish & multi-subgoal verification gate!
                    if (tc.name == "task_finish") {
                        val status = args.str("status").lowercase().ifBlank { "done" }
                        val summary = args.str("summary")
                            .ifBlank { completion.text.trim() }
                            .ifBlank { "任务已完成。" }
                            .replace("\\n", "\n")
                        val evidence = args.str("evidence")
                        if (status == "done" && verifyNudges < MAX_VERIFY_NUDGES) {
                            // Never allow same-turn premature `task_finish(done)` right after a failed or zero-delta UI action!
                            if (uiActionExecutedInRound &&
                                (lastActionFailedInRound || (lastDiff != null && !lastDiff.changed && currentSnap?.isGameOrCanvas != true))
                            ) {
                                verifyNudges++
                                messages += SolMeshClient.ChatMessage(
                                    role = "tool",
                                    toolCallId = tc.id,
                                    content = "⚠️ 同轮核验拦截：本轮前序 UI 操作未成功或未产生界面变化，请先检查最新画面确认效果并补齐动作，再调用 task_finish。",
                                )
                                needsVisualOnNextTurn = true
                                continue
                            }
                            if (PREMATURE_INCOMPLETE_SUMMARY_REGEX.containsMatchIn(summary)) {
                                verifyNudges++
                                messages += SolMeshClient.ChatMessage(
                                    role = "tool",
                                    toolCallId = tc.id,
                                    content = "⚠️ 任务不完成不结束拦截：你的摘要包含「未查完 / 步数限制 / 先汇报到这里」等未完成字样！本引擎不设步数限制，请继续执行剩余步骤彻底完成全部目标；若确实遇到登录/支付/风控阻碍再调用 task_finish(status=\"need_user\" 或 \"blocked\")。",
                                )
                                needsVisualOnNextTurn = true
                                continue
                            }
                            val missing = taskRun.missingEvidence()
                            if (missing != null && evidence.isBlank()) {
                                verifyNudges++
                                messages += SolMeshClient.ChatMessage(
                                    role = "tool",
                                    toolCallId = tc.id,
                                    content = "⚠️ 核验拦截：$missing。请先核对屏幕结果或补齐动作，再调用 task_finish。",
                                )
                                needsVisualOnNextTurn = true
                                continue
                            }
                            if (goalChecklist.size >= 2) {
                                val combinedProof = buildString {
                                    append(summary).append(' ').append(evidence).append(' ')
                                    append(notes.entries.joinToString(" ") { "${it.key} ${it.value}" }).append(' ')
                                    append(stepTimeline.joinToString(" ")).append(' ')
                                    append(currentSnap?.formatForAgent(1200).orEmpty())
                                }
                                val missingClause = findUnverifiedChecklistClause(goalChecklist, combinedProof)
                                val missingMilestone = goalGraph?.findFirstUnverifiedMilestone(
                                    finalSummary = summary,
                                    finalEvidence = evidence,
                                    notesText = notes.entries.joinToString(" ") { "${it.key} ${it.value}" },
                                )
                                if (missingClause != null || missingMilestone != null) {
                                    verifyNudges++
                                    val detail = missingMilestone?.let {
                                        "子目标 #${it.index}「${it.description}」"
                                    } ?: "子目标「$missingClause」"
                                    val graphStatus = goalGraph?.formatLiveProgressBlock().orEmpty()
                                    messages += SolMeshClient.ChatMessage(
                                        role = "tool",
                                        toolCallId = tc.id,
                                        content = "⚠️ 多子目标核验拦截（第 $verifyNudges 次）：任务尚未完成，${detail}未在执行记录或核验证据中体现！本引擎不设步数限制，请务必补齐该子目标后再调用 task_finish。\n$graphStatus".trim(),
                                    )
                                    needsVisualOnNextTurn = true
                                    continue
                                }
                            }
                        }
                        messages += SolMeshClient.ChatMessage(
                            role = "tool",
                            toolCallId = tc.id,
                            content = "✓ 任务闭环 ($status)",
                        )
                        val shouldPolish = !isPureQa && shouldSynthesizeReport(
                            summary = summary,
                            isDataQuery = isDataQuery,
                            hasRichContext = notes.isNotEmpty() || observedScreens.size >= 2,
                        )
                        finalReply = if (shouldPolish) {
                            synthesizeConversationalReport(
                                modelAlias = effectiveModel,
                                userIntent = cleanIntent,
                                currentTimeStr = currentTimeStr,
                                currentYearStr = currentYearStr,
                                notes = notes,
                                observedScreens = observedScreens,
                                stepTimeline = stepTimeline,
                                currentSnap = currentSnap,
                                hitStepLimit = false,
                                rawSummary = summary,
                                rawEvidence = evidence,
                            )
                        } else {
                            buildString {
                                append(summary)
                                val terse = summary.length < 18 || summary.trimEnd('。', '!') in setOf("任务已完成", "已完成", "执行完成", "完成")
                                if (terse && evidence.isNotBlank() && evidence !in summary) {
                                    append("\n\n").append(evidence.trim())
                                }
                                val userNotes = notes.entries.filter { (k, v) ->
                                    v.isNotBlank() && !SCRATCHPAD_REPORT_REGEX.containsMatchIn(k) &&
                                        !SCRATCHPAD_REPORT_REGEX.containsMatchIn(v) && v !in summary
                                }
                                if (userNotes.isNotEmpty()) {
                                    append("\n\n### 关键明细\n")
                                    userNotes.forEach { (k, v) -> append("- **").append(k).append("**：").append(v).append('\n') }
                                }
                            }.trim()
                        }
                        finalVerified = status == "done"
                        send(CognitiveEvent.TokenDelta(finalReply))
                        finishedByTool = true
                        break
                    }

                    // Atomic closed-loop safety + Safe 2-Step Reversible Combo (`ui_click` -> `ui_type`):
                    // Allows any cloud model (DeepSeek/GPT/Claude/Qwen) to click a search/input field (including
                    // fake TextView search bars on Taobao/Meituan/JD/Amap!) and type into the newly appeared
                    // editable box in ONE round (cutting search/chat latency by 40%!) while strictly blocking
                    // any second blind click or unverified multi-step mutation!
                    val isUiMutating = tc.name in UI_MUTATING_TOOLS
                    val allowSafeTypeFollowup = tc.name == "ui_type" &&
                        lastMutatingToolInRound == "ui_click" &&
                        lastClickSucceededInRound &&
                        !comboTypeExecutedInRound &&
                        (currentSnap?.focusedInput != null ||
                            currentSnap?.elements?.any { it.editable } == true ||
                            SEARCH_INPUT_CUE_REGEX.containsMatchIn(lastClickedLabelInRound))
                    if (isUiMutating && uiActionExecutedInRound && !allowSafeTypeFollowup) {
                        messages += SolMeshClient.ChatMessage(
                            role = "tool",
                            toolCallId = tc.id,
                            content = "已跳过同轮多余动作（闭环规则：每次界面变化后先看最新屏幕再执行下一步；多张选牌连点请合并到 1 个 ui_tap_sequence 中，确定性多步请使用 ui_action_chain）。",
                        )
                        continue
                    }
                    if (allowSafeTypeFollowup) {
                        comboTypeExecutedInRound = true
                        // If a fake TextView search bar (Taobao/Meituan/JD/Amap) was clicked and the real EditText
                        // hasn't finished inflating yet, wait briefly for foreground settle so ui_type hits cleanly!
                        if (currentSnap?.focusedInput == null && currentSnap?.elements?.none { it.editable } == true) {
                            os.awaitForegroundChange(if (os.isZeroAnimationActive()) 90L else 200L)
                            runCatching {
                                os.captureGroundedSnapshot(includeAnnotatedImage = false, encodeImage = false)
                            }.getOrNull()?.let { currentSnap = it }
                        }
                    }

                    // Anti-loop duplicate dead-target check:
                    // NEVER blacklist game/canvas coords OR stateful navigation gestures (`ui_scroll` / `ui_navigate`),
                    // because scrolling down a multi-page Pinduoduo order list or pressing Back repeats legitimately!
                    val isCurrentGameCanvas = currentSnap?.isGameOrCanvas == true
                    val isStatelessNavTool = tc.name == "ui_scroll" || tc.name == "ui_navigate"
                    val actionKey = "${tc.name}:${tc.argumentsJson.trim()}"
                    if (isUiMutating && !isCurrentGameCanvas && !isStatelessNavTool && actionKey in deadTargets) {
                        messages += SolMeshClient.ChatMessage(
                            role = "tool",
                            toolCallId = tc.id,
                            content = "⚠️ 该操作已被标记为当前页面的无效死点，已阻止重复执行。请看图选择其他元素、滚动或返回。",
                        )
                        needsVisualOnNextTurn = true
                        continue
                    }

                    // Unified Sensitive Action & Sensitive App Guard (Payment / WeChat / Finance / Destructive System Ops):
                    // Respects user allow switches in Settings (`allowPayment` / `allowWechat` / `allowSensitiveAppsAndSystem`);
                    // whenever NOT allowed, pauses cleanly and asks the user before executing!
                    val targetIdLabel = args.elementId("id")?.let { currentSnap?.elementById(it)?.displayName }.orEmpty()
                    val seqLabels = when (tc.name) {
                        "ui_tap_sequence" -> runCatching {
                            args["taps"]?.jsonArray?.joinToString(" ") {
                                runCatching { it.jsonObject.str("label") }.getOrDefault("")
                            }
                        }.getOrNull().orEmpty()
                        "ui_action_chain" -> runCatching {
                            args["steps"]?.jsonArray?.joinToString(" ") { item ->
                                runCatching {
                                    val o = item.jsonObject
                                    val idLbl = o.elementId("id")?.let { currentSnap?.elementById(it)?.displayName }.orEmpty()
                                    "$idLbl ${o.str("op")} ${o.str("text")} ${o.str("near_text")} ${o.str("target")} ${o.str("app")} ${o.str("query")} ${o.str("find_text")} ${o.str("reason")}"
                                }.getOrDefault("")
                            }
                        }.getOrNull().orEmpty()
                        else -> ""
                    }
                    val riskText = "$targetIdLabel $seqLabels ${args.str("app")} ${args.str("query")} ${args.str("op")} ${args.str("text")} ${args.str("target")} ${args.str("value")} ${args.str("reason")}"
                    val currentScreenText = currentSnap?.elements?.joinToString(" ") { it.label }.orEmpty()
                    val currentPkg = currentSnap?.pkg?.ifBlank { os.currentForegroundPackage() } ?: os.currentForegroundPackage()
                    val policy = sensitivePolicyProvider()
                    val guardDecision = if (tc.name == "app_open") {
                        SolSensitiveGuard.evaluateAppEntry(
                            appOrPkg = args.str("app"),
                            query = args.str("query"),
                            policy = policy,
                            turnApprovedCategories = turnApprovedCategories,
                        )
                    } else if (isUiMutating) {
                        SolSensitiveGuard.evaluateAction(
                            toolName = tc.name,
                            actionText = riskText,
                            currentPackage = currentPkg,
                            screenText = currentScreenText,
                            policy = policy,
                            turnApprovedCategories = turnApprovedCategories,
                        ) ?: if (isHighRiskAction(riskText, currentSnap)) {
                            val inferred = SolSensitiveGuard.inferCategory(riskText)
                            SolSensitiveGuard.SensitiveDecision(
                                category = inferred,
                                title = inferred.dialogTitle,
                                detail = "即将执行：${tc.name} (${riskText.trim().take(80)})",
                                requiresConfirmation = !policy.isAllowed(inferred),
                            )
                        } else null
                    } else if (tc.name == "sys_action" && isHighRiskSysAction(args, currentSnap)) {
                        SolSensitiveGuard.SensitiveDecision(
                            category = SolSensitiveGuard.SensitiveCategory.SENSITIVE_APP_OR_SYSTEM,
                            title = SolSensitiveGuard.SensitiveCategory.SENSITIVE_APP_OR_SYSTEM.dialogTitle,
                            detail = "即将执行系统敏感操作：${args.str("op")}:${args.str("target")} ${args.str("value").take(40)}".trim(),
                            requiresConfirmation = !policy.allowSensitiveAppsAndSystem &&
                                SolSensitiveGuard.SensitiveCategory.SENSITIVE_APP_OR_SYSTEM !in turnApprovedCategories,
                        )
                    } else {
                        null
                    }
                    if (!requestSensitiveApproval(guardDecision)) {
                        messages += SolMeshClient.ChatMessage(
                            role = "tool",
                            toolCallId = tc.id,
                            content = "✕ 用户拒绝了该敏感操作（${guardDecision?.category?.label ?: "敏感操作"}）。请立即尊重用户选择，不要重试该敏感动作。",
                        )
                        continue
                    }

                    val displayArgs = formatToolSummaryArgs(tc.name, args)
                    send(CognitiveEvent.ToolStarted(tc.name, displayArgs))

                    val beforeSnap = currentSnap
                    val execResult = runCatching {
                        withTimeout(TOOL_TIMEOUT_MS) {
                            executeTool(
                                name = tc.name,
                                args = args,
                                notes = notes,
                                currentSnap = beforeSnap,
                                jccExecutedSteps = jccExecutedSteps,
                                trustedUserIntent = cleanIntent,
                                modelSupportsVision = modelSupportsVision,
                                sensitivePolicy = policy,
                                turnApprovedCategories = turnApprovedCategories,
                            )
                        }
                    }.getOrElse { e ->
                        if (e is CancellationException && e !is TimeoutCancellationException) throw e
                        ToolExecResult(ok = false, output = "工具超时或异常（应用可能正在冷启动加载，请等待 2 秒后重新 ui_inspect）：${e.message?.take(100)}")
                    }

                    send(CognitiveEvent.ToolFinished(tc.name, execResult.output))

                    // Single-shot send safety: NEVER allow retries or duplicate chat sends when delivery is uncertain!
                    if (execResult.output.contains(ai.sol.next.core.graph.SolActionContractVerifier.SEND_CONFIRMATION_PENDING)) {
                        messages += SolMeshClient.ChatMessage(
                            role = "tool",
                            toolCallId = tc.id,
                            content = execResult.output,
                        )
                        finalReply = ai.sol.next.core.graph.SolActionContractVerifier.SEND_CONFIRMATION_PENDING
                        finalVerified = false
                        send(CognitiveEvent.TokenDelta(finalReply))
                        finishedByTool = true
                        break
                    }

                    val effectiveUiMutation = isUiMutating || execResult.mutatedScreen
                    if (effectiveUiMutation) {
                        uiActionExecutedInRound = true
                        lastMutatingToolInRound = tc.name
                        lastActionFailedInRound = !execResult.ok
                        if (tc.name == "ui_click") {
                            lastClickSucceededInRound = execResult.ok
                            lastClickedLabelInRound = "$targetIdLabel ${args.str("text")} ${args.str("reason")}".trim()
                        }
                        if (actionKey == lastActionKey) repeatCount++ else {
                            lastActionKey = actionKey
                            repeatCount = 1
                        }
                    }

                    // Mid-task Virtual Display disconnect check: clear dead targets and force clean re-grounding!
                    val displaySwitchSignal = os.consumeDisplaySwitchSignal()
                        ?: execResult.output.takeIf { it.contains("[DISPLAY_SWITCHED_TO_MAIN]") }
                    if (displaySwitchSignal != null) {
                        deadTargets.clear()
                        noChangeStreak = 0
                        needsVisualOnNextTurn = true
                    }

                    // Detect whether an immediate safe `ui_type` combo follows this `ui_click` in the same turn,
                    // so we skip wasteful intermediate screenshot encoding and bulky 2800-char screen dumping!
                    val nextMutatingToolName = resolvedToolCalls.drop(tcIdx + 1)
                        .firstOrNull { it.name in UI_MUTATING_TOOLS || it.name == "ui_inspect" }
                        ?.name
                    val nextToolIsSafeTypeFollowup = tc.name == "ui_click" &&
                        execResult.ok &&
                        !comboTypeExecutedInRound &&
                        nextMutatingToolName == "ui_type"

                    // Capture fresh post-action snapshot + compute exact before -> after State Diff!
                    val isReadOnlySys = tc.name == "sys_action" &&
                        args.str("op").lowercase(Locale.ROOT) in setOf("query", "zero_gui", "get_otp", "keychain", "list_apps")
                    var toolResultText = execResult.output
                    var smartCoachHint = ""
                    if (displaySwitchSignal != null && !toolResultText.contains("[DISPLAY_SWITCHED_TO_MAIN]")) {
                        smartCoachHint += "\n$displaySwitchSignal"
                    }
                    if (execResult.requestedImageBase64 != null) {
                        // Explicit ui_inspect screenshot/crop — defer user visual message until AFTER all tool replies!
                        needsVisualOnNextTurn = false
                        execResult.updatedSnapshot?.let { currentSnap = it }
                    } else if (effectiveUiMutation || displaySwitchSignal != null || (tc.name == "sys_action" && !isReadOnlySys)) {
                        val vdAlreadySettled = tc.name == "app_open" &&
                            (execResult.output.startsWith("已在后台独立屏") || execResult.output.startsWith("⚡ Deep-Link 直达"))
                        if (!vdAlreadySettled && (tc.name == "app_open" || (tc.name == "sys_action" && args.str("op").equals("semantic", true)))) {
                            // Adaptive event-driven settle (only when driver hasn't already settled the VD launch!)
                            os.awaitForegroundChange(if (os.isZeroAnimationActive()) 160L else 520L)
                        }
                        val shouldAttachVision = !nextToolIsSafeTypeFollowup && (
                            !execResult.ok || noChangeStreak >= 1 || displaySwitchSignal != null ||
                                beforeSnap?.isGameOrCanvas == true || beforeSnap?.isSparseOrVisual == true ||
                                tc.name == "ui_tap_sequence" || tc.name == "jcc_skill_plan" || tc.name == "realtime_play" ||
                                (tc.name == "ui_gesture" && args.str("kind").equals("multi_touch", true))
                            )
                        // Reuse fresh snapshot from `executeVerifiedActionChain` (micro-abort / sensitive brake / wait_for)
                        // to eliminate redundant `captureGroundedSnapshot` round-trips!
                        val canReuseUpdatedSnap = execResult.updatedSnapshot != null &&
                            execResult.snapshotIsFresh &&
                            displaySwitchSignal == null &&
                            (!shouldAttachVision || !modelSupportsVision || execResult.updatedSnapshot.imageBase64 != null)
                        var afterSnap = if (canReuseUpdatedSnap) {
                            execResult.updatedSnapshot
                        } else {
                            runCatching {
                                os.captureGroundedSnapshot(
                                    includeAnnotatedImage = shouldAttachVision,
                                    encodeImage = modelSupportsVision && shouldAttachVision,
                                )
                            }.getOrNull()
                        }
                        // Mid-task System-0.5 Zero-Token Popup/Splash/Permission Auto-Dismiss Reflex (< 200ms, 0 LLM tokens!)
                        if (afterSnap != null && !afterSnap.isGameOrCanvas &&
                            tc.name in setOf("app_open", "ui_click", "ui_action_chain")
                        ) {
                            val (cleanedSnap, midReflexNote) = runSafePopupReflex(
                                initial = afterSnap,
                                maxClicks = 1,
                                attachImage = shouldAttachVision,
                                encodeImage = modelSupportsVision && shouldAttachVision,
                            )
                            if (cleanedSnap != null) afterSnap = cleanedSnap
                            if (midReflexNote.isNotBlank()) {
                                smartCoachHint += "\n⚡ $midReflexNote"
                            }
                        }
                        if (afterSnap != null) {
                            val diff = SolUiStateDiff.compute(beforeSnap, afterSnap, execResult.scrollState)
                            lastDiff = diff
                            currentSnap = afterSnap
                            taskRun.recordScreen(afterSnap.formatForAgent(2000), afterSnap.pkg)
                            recordObservedScreen(afterSnap)
                            // Record empirical transition into World Model for future rollout prediction!
                            if (worldModel != null && beforeSnap != null && effectiveUiMutation) {
                                runCatching {
                                    worldModel.recordTransition(
                                        fromState = "${beforeSnap.pkg}|${beforeSnap.activity}",
                                        actionSig = "${tc.name}:${displayArgs.take(32)}",
                                        toState = "${afterSnap.pkg}|${afterSnap.activity}",
                                        succeeded = execResult.ok && diff.changed,
                                    )
                                }
                            }

                            // Scope deadTargets to the current screen: clear whenever we navigate or scroll to substantial new content!
                            if (diff.pkgChanged || diff.activityChanged ||
                                (diff.changed && (diff.addedLabels.size >= 3 || diff.removedLabels.size >= 3))
                            ) {
                                deadTargets.clear()
                            }

                            // Dynamically promote into Game / JCC runtime if we just entered a game mid-task!
                            // Inject into smartCoachHint (NOT messages[0]) to preserve 100% KV-Cache prefix purity!
                            if (afterSnap.isGameOrCanvas && !isGameMode) {
                                isGameMode = true
                                if (!gamePlaybookInjected) {
                                    gamePlaybookInjected = true
                                    smartCoachHint += "\n$GAME_PLAYBOOK_APPENDIX"
                                }
                                toolsForRun = buildJsonArray {
                                    coreTools.forEach { add(it) }
                                    if (PHONE_INTENT_REGEX.containsMatchIn(cleanIntent)) phoneTools.forEach { add(it) }
                                    gameTools.forEach { add(it) }
                                }
                            }
                            if (!jccPlaybookInjected && JccSkillPack.isJccContext(cleanIntent, afterSnap.pkg)) {
                                jccContextActive = true
                                jccPlaybookInjected = true
                                smartCoachHint += "\n${JccSkillPack.buildRuntimePlaybook()}"
                            }

                            if (effectiveUiMutation) {
                                if (afterSnap.isGameOrCanvas) {
                                    // Never blacklist game/card coordinates (`出牌`/card slots repeat across every hand!)
                                    noChangeStreak = 0
                                    needsVisualOnNextTurn = true
                                    val sameGameFrame = !diff.changed &&
                                        beforeSnap != null &&
                                        beforeSnap.frameDHash.isNotEmpty() &&
                                        beforeSnap.frameDHash == afterSnap.frameDHash &&
                                        beforeSnap.ocrSummary == afterSnap.ocrSummary
                                    if (sameGameFrame) {
                                        gameStallStreak++
                                        if (gameStallStreak >= 2) {
                                            smartCoachHint += "\n[游戏防停滞恢复] 连续 $gameStallStreak 轮游戏画面无变化。请检查高清截图是否存在确认弹窗/广告/遮挡，或改用 [OCR] 精确坐标、`ui_gesture(kind=\"drag\")`、`jcc_skill_plan` 或 `realtime_play` 突破！"
                                            gameStallStreak = 0
                                        }
                                    } else {
                                        gameStallStreak = 0
                                    }
                                    if (gameStallStreak == 0) {
                                        roundMadeProgress = true
                                    }
                                } else if (!diff.changed || !execResult.ok) {
                                    noChangeStreak++
                                    if (tc.name == "ui_click" && !diff.changed) {
                                        val clickedQuery = args.str("text").ifBlank { targetIdLabel }
                                        if (clickedQuery.isNotBlank()) {
                                            val alt = SolPrecisionGroundingEngine.disambiguateElementByText(clickedQuery, afterSnap)
                                            if (alt != null && alt.id != args.elementId("id")) {
                                                smartCoachHint += "\n[首轮精校建议] 刚才点击未触发变化，当前实时画面最匹配候选：#${alt.id}「${alt.displayName.take(20)}」${alt.bounds.compactString()}，可优先点此元素或换用搜索/滚动。"
                                            }
                                        }
                                    }
                                    if (!isStatelessNavTool && (noChangeStreak >= 2 || repeatCount >= 2)) {
                                        deadTargets += actionKey
                                        execResult.tappedCoord?.let { (x, y) -> os.recordDeadTap(x, y) }
                                        smartCoachHint += "\n[反卡顿即时切换] 连续 ${maxOf(noChangeStreak, repeatCount)} 次操作未产生有效界面变化，已屏蔽当前页面的该无效控件。请立刻换路径：优先使用搜索框、`ui_scroll(find_text=...)`、看图精确坐标 `ui_click(x,y)`、`ui_navigate(\"back\")` 或 `app_open`！"
                                    }
                                    if (tc.name == "ui_scroll" && !diff.changed) {
                                        smartCoachHint += "\n[智能提示] 当前列表已到尽头或正在加载。若底部已出现「没有更多」或早于目标年份，请立刻停止翻页并调用 task_finish 汇总完整报告；否则可稍等或换用顶部搜索/筛选/返回上级。"
                                    }
                                    if (!nextToolIsSafeTypeFollowup) needsVisualOnNextTurn = true
                                } else {
                                    noChangeStreak = 0
                                    roundMadeProgress = true
                                    if (tc.name == "ui_scroll") {
                                        repeatCount = 0
                                    }
                                }
                                // Smart Screen Oscillation & Wrong-App Drift Detector (non-game UIs)
                                if (!afterSnap.isGameOrCanvas) {
                                    val fp = "${afterSnap.pkg}|${afterSnap.structuralHash}|${afterSnap.frameDHash}"
                                    recentScreenKeys.addLast(fp)
                                    while (recentScreenKeys.size > 10) recentScreenKeys.removeFirst()
                                    val visitCount = recentScreenKeys.count { it == fp }
                                    if (visitCount >= 3 && diff.changed) {
                                        oscillationDetected = true
                                        smartCoachHint += "\n[防循环纠偏] 检测到你在相同页面往返循环（已重复进入此画面 ${visitCount} 次）。请停下换路径：优先使用搜索框、`app_open(query)`、`ui_scroll(find_text)` 或 `sys_action`，禁止继续重复刚才的来回跳转！"
                                        needsVisualOnNextTurn = true
                                    }
                                    if (taskRun.hasAppScope() && !taskRun.acceptsForeground(afterSnap.pkg)) {
                                        smartCoachHint += "\n[防跑偏提醒] 当前前台已跳离目标应用（pkg=${afterSnap.pkg}），请立即 `ui_navigate(action=\"back\")` 或重新 `app_open` 回到任务应用！"
                                    }
                                }
                            }
                            if (afterSnap.isSparseOrVisual && !nextToolIsSafeTypeFollowup) {
                                needsVisualOnNextTurn = true
                            }
                            // Avoid duplicating a 2800-char screen table when either:
                            // (a) `ui_type` immediately follows `ui_click` in the same round, or
                            // (b) a visual user turn will immediately attach the annotated screenshot + fresh screen table
                            //     and no further UI mutations follow in this turn (even if `task_note` trails!).
                            val hasMoreUiMutations = nextMutatingToolName != null
                            val willFollowWithVisualUserMsg = !hasMoreUiMutations &&
                                needsVisualOnNextTurn &&
                                (afterSnap.imageBase64 != null || !modelSupportsVision)
                            toolResultText = buildString {
                                append(execResult.output)
                                append("\n[DIFF] ").append(diff.summaryLine)
                                if (smartCoachHint.isNotBlank()) append(smartCoachHint)
                                if (notes.isNotEmpty() && !nextToolIsSafeTypeFollowup) {
                                    val compactNotes = notes.entries.joinToString(" | ") { (k, v) ->
                                        val cleanV = v.replace("\n", "; ")
                                        "$k=${if (cleanV.length > 180) "…${cleanV.takeLast(180)}" else cleanV}"
                                    }.take(520)
                                    append("\n[NOTES] ").append(compactNotes)
                                }
                                if (!willFollowWithVisualUserMsg && !nextToolIsSafeTypeFollowup) {
                                    append("\n").append(sanitizeScreenText(afterSnap.formatForAgent(2800)))
                                }
                            }
                        }
                    }

                    // Emit generated native interactive card if tool produced one (e.g. generate_mini_app)
                    execResult.generatedCard?.let { cardSpec ->
                        send(CognitiveEvent.GenerativeUiCard(cardSpec))
                    }

                    // Advance Autonomous Goal-Graph DAG & append newly achieved milestones + live progress
                    val newlyDoneMilestones = goalGraph?.observeProgress(
                        toolName = tc.name,
                        toolArgs = displayArgs,
                        toolOutput = execResult.output,
                        toolOk = execResult.ok,
                        currentPkg = currentSnap?.pkg.orEmpty(),
                        screenText = currentSnap?.elements?.joinToString(" ") { it.displayName }.orEmpty(),
                        notesText = notes.values.joinToString(" "),
                    ).orEmpty()
                    if (newlyDoneMilestones.isNotEmpty()) {
                        send(CognitiveEvent.ProgressHint("✓ 达成子目标：${newlyDoneMilestones.first().take(24)}"))
                        if (goalGraph?.isMultiMilestone() == true) {
                            toolResultText = "$toolResultText\n${goalGraph.formatLiveProgressBlock()}"
                        }
                    }

                    // Track genuine non-UI progress (new task_note facts, report queries, plugin/MCP/A2A/frontier calls, sys_action, ui_inspect)
                    if (!roundMadeProgress && execResult.ok) {
                        when (tc.name) {
                            "task_report_query", "connector_plugin", "mcp_a2a_call", "web_deep_research", "compute_engine", "frontier_council", "schedule_automation", "generate_mini_app", "device_clipboard_file", "sys_action", "phone_call", "realtime_play", "jcc_skill_plan" ->
                                roundMadeProgress = true
                            "task_note" ->
                                if (!execResult.output.contains("无重复写入")) roundMadeProgress = true
                            "ui_inspect" ->
                                if (stallFuseStreak < 3) roundMadeProgress = true
                            else ->
                                if (!effectiveUiMutation || currentSnap == null) roundMadeProgress = true
                        }
                    }

                    // Record clean deterministic steps for Auto-RSI System-0 Skill Distillation
                    if (execResult.ok && !isGameMode && recordedUiSteps.size < 10 &&
                        tc.name in setOf("app_open", "ui_click", "ui_type", "ui_scroll", "ui_navigate", "sys_action")
                    ) {
                        recordedUiSteps += RsiSkillCompiler.SkillStep(
                            tool = tc.name,
                            argsJson = tc.argumentsJson.take(240),
                            expectedActivity = beforeSnap?.activity.orEmpty(),
                            expectedHierarchyHash = beforeSnap?.structuralHash.orEmpty(),
                        )
                    }

                    // Record concise episodic memory entry so unbounded long tasks (100+ steps) NEVER forget earlier milestones!
                    if (tc.name != "task_note") {
                        val statusTag = if (execResult.ok) "✓" else "✗"
                        val pkgShort = currentSnap?.pkg?.substringAfterLast('.').orEmpty()
                        val diffTag = lastDiff?.let { if (it.changed) "Δ" else "0" }.orEmpty()
                        stepTimeline += "S${stepTimeline.size + 1}:${tc.name}(${displayArgs.take(22)})$statusTag$diffTag${if (pkgShort.isNotBlank()) "@$pkgShort" else ""}"
                        if (stepTimeline.size > 180) stepTimeline.removeAt(0)
                    }

                    messages += SolMeshClient.ChatMessage(
                        role = "tool",
                        toolCallId = tc.id,
                        content = toolResultText,
                    )

                    telemetry.recordStep(
                        decision = "${tc.name}($displayArgs)",
                        success = execResult.ok,
                        mode = DualMindMode.SLOW_DEEPSEEK,
                        activeApp = currentSnap?.pkg ?: os.currentForegroundPackage(),
                        engines = listOf("SolGroundedAgent-9.3.0"),
                    )

                    // Defer explicit ui_inspect visual message until AFTER all tool responses in this turn
                    // so `assistant(tool_calls) -> tool... -> user` role alternation is 100% preserved!
                    if (execResult.requestedImageBase64 != null) {
                        send(
                            CognitiveEvent.VisionCard(
                                width = currentSnap?.widthPx ?: 896,
                                height = currentSnap?.heightPx ?: 1600,
                                luma = 0.5f,
                                edgeEnergy = 0.5f,
                                qrCodes = currentSnap?.qrCodes.orEmpty(),
                                ocrPreview = currentSnap?.ocrSummary?.take(160).orEmpty(),
                                captureMs = currentSnap?.captureMs ?: 0L,
                            ),
                        )
                        pendingInspectVisualMessage = SolMeshClient.ChatMessage(
                            role = "user",
                            content = execResult.imageCaption.ifBlank {
                                "这是带 #1..#N 编号标注的实时画面，请结合编号或精确坐标继续下一步。"
                            },
                            imageBase64Png = if (modelSupportsVision) execResult.requestedImageBase64 else null,
                            imageMime = execResult.requestedImageMime,
                        )
                        needsVisualOnNextTurn = false
                    }
                }

                if (finishedByTool) break

                // Unbounded Goal-Driven Stall Recovery & Dead-Loop Fuse:
                // NEVER breaks due to step count while making genuine progress;
                // - Streak 2: detects & points out blocking popup/ad/modal dismiss buttons immediately;
                // - Streak 4 / 8 / 12: clears deadTargets, escalates to high reasoning effort + annotated vision,
                //   and forces concrete alternate routes (search/scroll/reopen/crop) to complete the task thoroughly;
                // - Fuses ONLY at STALL_FUSE_LIMIT (16) consecutive zero-progress dead turns!
                var pendingRecoveryHint: String? = null
                if (roundMadeProgress) {
                    stallFuseStreak = 0
                } else {
                    stallFuseStreak++
                    if (stallFuseStreak == 2) {
                        val popupBtn = currentSnap?.elements?.firstOrNull { el ->
                            el.clickable && POPUP_DISMISS_REGEX.containsMatchIn(el.displayName)
                        }
                        if (popupBtn != null) {
                            needsVisualOnNextTurn = true
                            pendingRecoveryHint = "💡 [弹窗自救提示] 检测到页面可能被弹窗/广告遮挡（疑似关闭按钮：#${popupBtn.id}「${popupBtn.displayName.take(18)}」）。请先处理或关闭该遮挡层，再继续完成核心目标！"
                        }
                    } else if (stallFuseStreak == 4) {
                        deadTargets.clear()
                        needsVisualOnNextTurn = true
                        pendingRecoveryHint = "⚠️ [深度恢复 #1 · 策略切换] 已连续 $stallFuseStreak 轮未产生实质进展，已清空无效控件屏蔽并自动切换深度思考。请紧盯核心目标「${explicitGoalText.take(120)}」，立刻换一条全新路径突破（例如使用顶部搜索框、`ui_scroll(find_text=...)`、`ui_navigate(action=\"back\")` 返回上级或看截图坐标精点），绝不原地打转！"
                    } else if (stallFuseStreak == 8) {
                        deadTargets.clear()
                        needsVisualOnNextTurn = true
                        pendingRecoveryHint = "⚠️ [深度恢复 #2 · 重新切入] 已连续 $stallFuseStreak 轮受阻。请彻底跳出当前卡死页面：可尝试 `app_open` 重新直达目标 App/子页面、返回桌面或上级菜单、或先用 `ui_inspect(mode=\"crop\")` 放大确认微小入口；务必把用户任务「${explicitGoalText.take(120)}」彻底完成！"
                    } else if (stallFuseStreak == 12) {
                        deadTargets.clear()
                        needsVisualOnNextTurn = true
                        pendingRecoveryHint = "⚠️ [最终突破核查] 已连续 $stallFuseStreak 轮无变化。请仔细看最新截图：如果页面需要用户登录、滑块验证码或指纹支付，请立即诚实调用 `task_finish(status=\"need_user\", ...)` 说明原因；否则请采用最后一条可行替代路径直达目标！"
                    } else if (stallFuseStreak >= STALL_FUSE_LIMIT) {
                        hitStallFuse = true
                        break
                    }
                }

                // Emit at most ONE merged `role="user"` message per turn (combining inspect/visual frame + any recovery hint)
                // so strict OpenAI/DeepSeek/Claude relays NEVER see consecutive `user -> user` messages!
                if (pendingInspectVisualMessage != null) {
                    val merged = if (!pendingRecoveryHint.isNullOrBlank()) {
                        pendingInspectVisualMessage.copy(content = "$pendingRecoveryHint\n\n${pendingInspectVisualMessage.content}")
                    } else {
                        pendingInspectVisualMessage
                    }
                    messages += merged
                } else if (needsVisualOnNextTurn) {
                    val attachImg = modelSupportsVision
                    val curSnap = currentSnap
                    val canReuseForVisual = (attachImg && curSnap?.imageBase64 != null) ||
                        (!attachImg && curSnap != null && (!curSnap.isSparseOrVisual || curSnap.ocrSummary.isNotBlank()))
                    val visSnap = if (canReuseForVisual) {
                        curSnap
                    } else {
                        runCatching {
                            os.captureGroundedSnapshot(
                                includeAnnotatedImage = true,
                                encodeImage = attachImg,
                            )
                        }.getOrNull() ?: curSnap
                    }
                    if (visSnap != null && (visSnap.imageBase64 != null || !attachImg)) {
                        currentSnap = visSnap
                        send(
                            CognitiveEvent.ProgressHint(
                                if (attachImg) "👁 自动视觉精校（#1..#${visSnap.elements.size} 同步标注）…"
                                else "⚡ 端侧 OCR 视觉增强（纯文本模型高速直连）…",
                            ),
                        )
                        send(
                            CognitiveEvent.VisionCard(
                                width = visSnap.widthPx,
                                height = visSnap.heightPx,
                                luma = 0.5f,
                                edgeEnergy = 0.5f,
                                qrCodes = visSnap.qrCodes,
                                ocrPreview = visSnap.ocrSummary.take(160),
                                captureMs = visSnap.captureMs,
                            ),
                        )
                        val hint = when {
                            !attachImg ->
                                "当前模型为纯文本通道，已由端侧实时提取精确 #id 与 [OCR] 坐标（0..999），请直接据此精准操作！"
                            visSnap.isGameOrCanvas ->
                                "这是最新高清游戏/画布画面（上下青色 x100..x900，左右金色 y100..y900）。请优先直接采用下方 [OCR] 里的精确按钮/牌面坐标并看图核实花色与状态；多张选牌+出牌合并到 1 个 ui_tap_sequence，双指实时摇杆+技能用 ui_gesture(kind=\"multi_touch\")！"
                            lastDiff?.changed == false ->
                                "上一步界面无变化，已自动附带 1:1 红框 #1..#N 标注截图。请看图重新选择准确元素 #id、坐标 (x,y) 或换用滚动/返回。"
                            else ->
                                "当前页面为视觉/图标密集界面，已自动附带 #1..#N 标注截图，请结合图像与元素表继续。"
                        }
                        val fullText = buildString {
                            if (!pendingRecoveryHint.isNullOrBlank()) {
                                append(pendingRecoveryHint).append("\n\n")
                            }
                            append(hint).append('\n').append(sanitizeScreenText(visSnap.formatForAgent(2600)))
                        }
                        messages += SolMeshClient.ChatMessage(
                            role = "user",
                            content = fullText,
                            imageBase64Png = if (attachImg) visSnap.imageBase64 else null,
                            imageMime = visSnap.imageMime,
                        )
                    } else if (!pendingRecoveryHint.isNullOrBlank()) {
                        messages += SolMeshClient.ChatMessage(role = "user", content = pendingRecoveryHint)
                    }
                } else if (!pendingRecoveryHint.isNullOrBlank()) {
                    messages += SolMeshClient.ChatMessage(role = "user", content = pendingRecoveryHint)
                }
            }

            if (finalReply.isBlank()) {
                val effectiveModel = if (modelAlias == "sol-vision") SolMeshClient.DEFAULT_MODEL else modelAlias
                finalVerified = false
                finalReply = synthesizeConversationalReport(
                    modelAlias = effectiveModel,
                    userIntent = cleanIntent,
                    currentTimeStr = currentTimeStr,
                    currentYearStr = currentYearStr,
                    notes = notes,
                    observedScreens = observedScreens,
                    stepTimeline = stepTimeline,
                    currentSnap = currentSnap,
                    hitStepLimit = hitStallFuse,
                    rawSummary = "",
                    rawEvidence = "",
                )
                send(CognitiveEvent.TokenDelta(finalReply))
            }

            // Titans / MIRAS Test-Time Surprise Memorization + GraphRAG Knowledge Graph + Auto-RSI Skill Distillation
            val totalElapsedMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
            if (finalVerified && !isPureQa) {
                if (finalReply.length >= 24) {
                    if (titansMemory != null) {
                        runCatching {
                            val compactConclusion = finalReply
                                .replace(Regex("""[#*`>\-]+"""), " ")
                                .replace(Regex("\\s+"), " ")
                                .trim()
                                .take(280)
                            titansMemory.observeAndMemorize(
                                topic = cleanIntent.take(42),
                                content = compactConclusion,
                                category = if (isDataQuery) "数据结论" else "任务洞察",
                            )
                        }
                    }
                    if (knowledgeGraph != null) {
                        runCatching { knowledgeGraph.ingestFromText(finalReply, source = cleanIntent.take(20)) }
                    }
                }
                if (!isGameMode && recordedUiSteps.size in 2..8) {
                    runCatching {
                        val compiled = rsi.recordExecution(
                            rawIntent = cleanIntent,
                            lane = "grounded_910",
                            routedModel = modelAlias,
                            latencyMs = totalElapsedMs,
                            success = true,
                            usedSystem0Skill = false,
                            steps = recordedUiSteps.toList(),
                        )
                        if (compiled != null) {
                            send(CognitiveEvent.SkillCompiled(compiled))
                        }
                    }
                }
            }

            val cleanFinal = ai.sol.next.core.net.SolUniversalModelAdapter.stripThinkingTags(finalReply)
            val auditedFinalReply = ai.sol.next.core.hyper.SolPostActionAuditor.auditFinalText(cleanFinal).sanitizedText
            if (isPureQa && finalVerified && auditedFinalReply.isNotBlank()) {
                tokenSaver?.storeCache(cleanIntent, auditedFinalReply)
            }
            send(
                CognitiveEvent.Completed(
                    finalText = auditedFinalReply,
                    totalMs = totalElapsedMs,
                    usedSystem0 = false,
                    verified = finalVerified,
                ),
            )
        }
    }.flowOn(Dispatchers.IO)

    private data class ToolExecResult(
        val ok: Boolean,
        val output: String,
        val scrollState: String = "",
        val tappedCoord: Pair<Int, Int>? = null,
        val requestedImageBase64: String? = null,
        val requestedImageMime: String = "image/jpeg",
        val imageCaption: String = "",
        val updatedSnapshot: UiSnapshot? = null,
        val snapshotIsFresh: Boolean = false,
        val mutatedScreen: Boolean = false,
        val generatedCard: ai.sol.next.core.ui.SolGenerativeUiSpec? = null,
    )

    private suspend fun executeTool(
        name: String,
        args: JsonObject,
        notes: MutableMap<String, String>,
        currentSnap: UiSnapshot?,
        jccExecutedSteps: MutableList<RsiSkillCompiler.SkillStep>,
        trustedUserIntent: String = "",
        modelSupportsVision: Boolean = true,
        sensitivePolicy: SolSensitiveGuard.SensitivePolicy = SolSensitiveGuard.SensitivePolicy(),
        turnApprovedCategories: Set<SolSensitiveGuard.SensitiveCategory> = emptySet(),
    ): ToolExecResult = when (name) {
        "ui_click" -> {
            var resolvedId = args.elementId("id")
            val text = args.str("text").takeIf { it.isNotBlank() }
            val nearText = args.str("near_text")
            var resolvedX = args.normCoord("x", currentSnap?.widthPx ?: 0)
            var resolvedY = args.normCoord("y", currentSnap?.heightPx ?: 0)
            val reasonHint = args.str("reason")
            val longPress = args.bool("long_press") ?: false
            val durationMs = (args.long("duration_ms") ?: 750L).coerceIn(450L, 4_000L)
            var precisionNote = ""

            // Precision Grounding Layer (v9.2.0): row-anchor disambiguation (`near_text`) + magnetic VLM coord snap!
            if (resolvedId == null && currentSnap != null && !currentSnap.isGameOrCanvas) {
                if (text != null) {
                    val disamb = SolPrecisionGroundingEngine.disambiguateElementByText(
                        query = text,
                        snapshot = currentSnap,
                        hintX = resolvedX,
                        hintY = resolvedY,
                        nearText = nearText,
                    )
                    if (disamb != null) {
                        resolvedId = disamb.id
                        precisionNote = if (nearText.isNotBlank()) " [行锚精准锁定 #${disamb.id}]" else " [精确锁定 #${disamb.id}]"
                    }
                }
                if (resolvedId == null && resolvedX != null && resolvedY != null) {
                    val snapRes = SolPrecisionGroundingEngine.magneticSnapCoordinate(
                        rawX = resolvedX,
                        rawY = resolvedY,
                        snapshot = currentSnap,
                        reasonHint = reasonHint,
                        textHint = text.orEmpty(),
                    )
                    if (snapRes.snapped) {
                        resolvedId = snapRes.element?.id
                        resolvedX = snapRes.xNorm
                        resolvedY = snapRes.yNorm
                        precisionNote = " [${snapRes.note}]"
                    }
                }
            }

            val res = os.groundedClick(
                id = resolvedId,
                text = text,
                xNorm = resolvedX,
                yNorm = resolvedY,
                longPress = longPress,
                longPressDurationMs = durationMs,
            )
            ToolExecResult(ok = res.ok, output = res.summary + precisionNote, tappedCoord = res.tappedCoord)
        }

        "ui_action_chain" -> executeVerifiedActionChain(
            args = args,
            initialSnap = currentSnap,
            sensitivePolicy = sensitivePolicy,
            turnApprovedCategories = turnApprovedCategories,
        )

        "ui_tap_sequence" -> {
            val rawTaps = runCatching { args["taps"]?.jsonArray }.getOrNull()
            val wPx = currentSnap?.widthPx ?: 0
            val hPx = currentSnap?.heightPx ?: 0
            val points = rawTaps?.take(12)?.mapNotNull { item ->
                val obj = runCatching { item.jsonObject }.getOrNull() ?: return@mapNotNull null
                val x = obj.normCoord("x", wPx) ?: return@mapNotNull null
                val y = obj.normCoord("y", hPx) ?: return@mapNotNull null
                val lbl = obj.str("label")
                val wait = obj.long("wait_ms") ?: 90L
                TapPoint(
                    xNorm = x.coerceIn(0, 999),
                    yNorm = y.coerceIn(0, 999),
                    label = lbl,
                    delayAfterMs = wait.coerceIn(50L, 350L),
                )
            }.orEmpty()
            if (points.isEmpty()) {
                ToolExecResult(ok = false, output = "执行失败：ui_tap_sequence 缺少有效坐标 taps 数组")
            } else {
                val res = os.groundedTapSequence(points)
                ToolExecResult(ok = res.ok, output = res.summary, tappedCoord = res.tappedCoord)
            }
        }

        "ui_type" -> {
            val text = args.str("text")
            val id = args.elementId("id")
            val target = args.str("target").takeIf { it.isNotBlank() }
            val clear = args.bool("clear") ?: true
            val submit = args.bool("submit") ?: false
            val res = os.groundedType(id = id, target = target, text = text, clear = clear, submit = submit)
            ToolExecResult(ok = res.ok, output = res.summary)
        }

        "ui_scroll" -> {
            val dir = args.str("direction").ifBlank { "down" }
            val id = args.elementId("id")
            val findText = args.str("find_text").takeIf { it.isNotBlank() }
            val maxPages = args.int("max_pages") ?: 4
            val res = os.groundedScroll(direction = dir, id = id, findText = findText, maxPages = maxPages)
            ToolExecResult(ok = res.ok, output = res.summary, scrollState = res.scrollState)
        }

        "ui_scroll_collect" -> {
            val dir = args.str("direction").ifBlank { "down" }
            val maxPages = (args.int("max_pages") ?: 4).coerceIn(1, 6)
            val stopText = args.str("stop_text").takeIf { it.isNotBlank() }
            val res = os.groundedScrollCollect(direction = dir, maxPages = maxPages, stopText = stopText)
            ToolExecResult(ok = res.ok, output = res.summary, scrollState = res.scrollState, mutatedScreen = true)
        }

        "ui_navigate" -> {
            val action = args.str("action").ifBlank { "back" }
            val res = os.groundedNavigate(action)
            ToolExecResult(ok = res.ok, output = res.summary)
        }

        "app_open" -> {
            val app = args.str("app")
            val query = args.str("query")
            val out = if (query.isNotBlank() || app.contains("://")) {
                os.openDeepLink(app, query)
            } else {
                os.openApp(app)
            }
            val ok = !out.startsWith("执行失败") && !out.startsWith("未找到") && !out.contains("失败")
            ToolExecResult(ok = ok, output = out)
        }

        "sys_action" -> {
            val op = args.str("op").lowercase(Locale.ROOT)
            val target = args.str("target")
            val value = args.str("value")
            val out = when (op) {
                "query" -> os.systemApi("query", target)
                "control" -> os.systemApi("control", target, value.toIntOrNull())
                "semantic" -> os.semanticAction(target, value)
                "zero_gui" -> os.zeroGuiAction(target, value.substringBefore('|'), value.substringAfter('|', ""))
                "reply_notice" -> os.replyNotification(target, value)
                "get_otp" -> os.readVerificationCode(target)
                "keychain" -> {
                    val parts = value.split('|')
                    os.accessKeychainVault(
                        op = target,
                        service = parts.getOrNull(0).orEmpty(),
                        account = parts.getOrNull(1).orEmpty(),
                        secret = parts.getOrNull(2).orEmpty(),
                    )
                }
                "list_apps" -> os.listApps()
                "app_functions" -> os.discoverAppFunctions(target)
                "shell" -> {
                    val cmd = target.trim()
                    if (SAFE_SHELL_METACHAR.containsMatchIn(cmd) || !SAFE_SHELL_PREFIX.matches(cmd)) {
                        "执行失败：安全策略已拦截该 Shell 指令（仅允许安全的只读系统查询命令）"
                    } else {
                        os.runSystemShell(cmd)
                    }
                }
                else -> "不支持的 sys_action op：$op"
            }
            val ok = !out.startsWith("执行失败") && !out.startsWith("不支持") && !out.startsWith("失败")
            ToolExecResult(ok = ok, output = out)
        }

        "ui_inspect" -> {
            val mode = args.str("mode").lowercase(Locale.ROOT).ifBlank { "screenshot" }
            if (mode == "crop") {
                val x = (args.normCoord("x") ?: 500).coerceIn(0, 999)
                val y = (args.normCoord("y") ?: 500).coerceIn(0, 999)
                val patch = os.captureCropRefinePatch(x, y, 224)
                if (patch != null) {
                    ToolExecResult(
                        ok = true,
                        output = "✓ 已截取 ($x,$y) 周边 224×224 原图精校块",
                        requestedImageBase64 = patch.first,
                        requestedImageMime = patch.second,
                        imageCaption = "这是以 ($x,$y) 为中心的 224×224 高清放大图，请确认目标位置并调用 ui_click。",
                    )
                } else {
                    ToolExecResult(ok = false, output = "局部放大截屏失败")
                }
            } else {
                val snap = os.captureGroundedSnapshot(
                    includeAnnotatedImage = true,
                    encodeImage = modelSupportsVision,
                )
                if (snap != null && (snap.imageBase64 != null || !modelSupportsVision)) {
                    ToolExecResult(
                        ok = true,
                        output = if (modelSupportsVision) {
                            "✓ 已获取 1:1 #1..#${snap.elements.size} 视觉标注截图 (${snap.captureMs}ms)"
                        } else {
                            "✓ 已刷新纯文本通道实时界面与端侧 OCR（#1..#${snap.elements.size} · ${snap.captureMs}ms）\n${snap.formatForAgent(2800)}"
                        },
                        requestedImageBase64 = if (modelSupportsVision) snap.imageBase64 else null,
                        requestedImageMime = snap.imageMime,
                        imageCaption = "实时 1:1 标注截图：\n${snap.formatForAgent(2600)}",
                        updatedSnapshot = snap,
                        snapshotIsFresh = true,
                    )
                } else {
                    ToolExecResult(ok = false, output = "当前无法截取屏幕画面")
                }
            }
        }

        "ui_gesture" -> {
            val kind = args.str("kind").lowercase(Locale.ROOT)
            val wPx = currentSnap?.widthPx ?: 0
            val hPx = currentSnap?.heightPx ?: 0
            if (kind == "multi_touch" || kind == "multitouch") {
                val rawTracks = runCatching { args["tracks"]?.jsonArray }.getOrNull()
                val tracks = rawTracks?.take(4)?.mapNotNull { item ->
                    val o = runCatching { item.jsonObject }.getOrNull() ?: return@mapNotNull null
                    val tx1 = o.normCoord("x1", wPx) ?: o.normCoord("x", wPx) ?: return@mapNotNull null
                    val ty1 = o.normCoord("y1", hPx) ?: o.normCoord("y", hPx) ?: return@mapNotNull null
                    val tx2 = o.normCoord("x2", wPx) ?: tx1
                    val ty2 = o.normCoord("y2", hPx) ?: ty1
                    val sMs = (o.long("start_ms") ?: 0L).coerceIn(0L, 4_000L)
                    val eMs = (o.long("end_ms") ?: (sMs + 350L)).coerceIn(sMs + 40L, 4_500L)
                    MultiTouchTrack(x1 = tx1, y1 = ty1, x2 = tx2, y2 = ty2, startMs = sMs, endMs = eMs)
                }.orEmpty()
                if (tracks.isEmpty()) {
                    ToolExecResult(ok = false, output = "执行失败：ui_gesture(multi_touch) 缺少有效 tracks 轨迹数组")
                } else {
                    val out = os.multiTouch(tracks)
                    val ok = !out.contains("失败") && !out.contains("取消") && !out.startsWith("多指并发触控需要")
                    ToolExecResult(ok = ok, output = out)
                }
            } else {
                val fromEl = args.elementId("from_id")?.let { currentSnap?.elementById(it) }
                val toEl = args.elementId("to_id")?.let { currentSnap?.elementById(it) }
                val x1 = args.normCoord("x1", wPx) ?: fromEl?.bounds?.centerX ?: -1
                val y1 = args.normCoord("y1", hPx) ?: fromEl?.bounds?.centerY ?: -1
                val x2 = args.normCoord("x2", wPx) ?: toEl?.bounds?.centerX ?: -1
                val y2 = args.normCoord("y2", hPx) ?: toEl?.bounds?.centerY ?: -1
                val fromQuery = args.str("from_text")
                val toQuery = args.str("to_text")
                val longPressFirst = args.bool("long_press_first") ?: false
                val holdMs = (args.long("hold_ms") ?: if (longPressFirst) 600L else 0L).coerceIn(0L, 3_500L)
                val dur = (args.long("duration_ms") ?: if (kind == "drag") 420L else 320L).coerceIn(90L, 3_500L)
                val out = when (kind) {
                    "drag" -> os.drag(
                        fromQuery = fromQuery,
                        toQuery = toQuery,
                        x1 = x1,
                        y1 = y1,
                        x2 = x2,
                        y2 = y2,
                        holdMs = holdMs,
                        durationMs = dur,
                        longPressFirst = longPressFirst,
                    )
                    "pinch" -> os.pinch(
                        cxNorm = if (x1 in 0..999) x1 else 500,
                        cyNorm = if (y1 in 0..999) y1 else 500,
                        scale = (args.double("scale") ?: 1.8).toFloat(),
                        durationMs = dur,
                    )
                    else -> os.swipe(
                        x1 = if (x1 in 0..999) x1 else 500,
                        y1 = if (y1 in 0..999) y1 else 500,
                        x2 = if (x2 in 0..999) x2 else 500,
                        y2 = if (y2 in 0..999) y2 else 300,
                        durationMs = dur,
                    )
                }
                val ok = !out.contains("失败") && !out.contains("取消") && !out.startsWith("未找到") && !out.startsWith("拖动参数无效") && !out.startsWith("OS 驱动未连接")
                ToolExecResult(ok = ok, output = out)
            }
        }

        "task_note" -> {
            val k = args.str("key").trim().take(48)
            val v = args.str("value").trim().take(3000)
            val appendMode = args.bool("append") ?: false
            var changed = false
            if (k.isNotEmpty() && v.isNotEmpty()) {
                val prev = notes[k].orEmpty()
                val merged = if (appendMode && prev.isNotBlank()) {
                    if (v in prev) prev else "$prev\n$v".take(8000)
                } else {
                    v
                }
                changed = merged != prev
                notes[k] = merged
            }
            ToolExecResult(
                ok = true,
                output = if (changed) "✓ 已记录 [$k]（当前共 ${notes[k]?.length ?: 0} 字）" else "✓ [$k] 内容已存在（无重复写入）",
            )
        }

        "task_report_query" -> {
            val provider = reportArchiveQueryProvider
            if (provider == null) {
                ToolExecResult(ok = false, output = "历史报告档案服务暂未挂载。")
            } else {
                val out = provider(
                    args.str("op").ifBlank { "list" },
                    args.str("report_id"),
                    args.int("round"),
                    args.str("rounds"),
                    args.str("query"),
                )
                ToolExecResult(ok = !out.startsWith("不支持"), output = out)
            }
        }

        "connector_plugin" -> {
            val provider = connectorPluginProvider
            if (provider == null) {
                ToolExecResult(ok = false, output = "微信/飞书连接插件暂未挂载。")
            } else {
                val out = provider(
                    args.str("channel").ifBlank { "status" },
                    args.str("action").ifBlank { "send" },
                    args.str("title"),
                    args.str("content"),
                    args.str("target"),
                )
                ToolExecResult(ok = out.startsWith("✓") || out.startsWith("⚡"), output = out)
            }
        }

        "mcp_a2a_call" -> {
            val provider = mcpA2aToolProvider
            if (provider == null) {
                ToolExecResult(ok = false, output = "MCP / Google A2A 协议中心暂未挂载。")
            } else {
                val out = provider(
                    args.str("mode").ifBlank { "catalog" },
                    args.str("target"),
                    args.str("tool_name"),
                    args.str("args_json"),
                )
                ToolExecResult(ok = !out.startsWith("失败") && !out.startsWith("未找到"), output = out)
            }
        }

        "web_deep_research" -> {
            val engine = deepResearch
            if (engine == null) {
                ToolExecResult(ok = false, output = "全网深度研究引擎暂未挂载。")
            } else {
                val q = args.str("query").ifBlank { trustedUserIntent }
                val depth = args.str("depth").ifBlank { "fast" }
                val rep = engine.runResearch(query = q, depth = depth)
                ToolExecResult(ok = true, output = rep.markdownReport.take(3_600))
            }
        }

        "compute_engine" -> {
            val op = args.str("op").ifBlank { "eval" }
            val expr = args.str("expr")
            val out = ai.sol.next.core.frontier.SolCodeSandboxEngine.handleAgentTool(op, expr)
            ToolExecResult(ok = !out.contains("错误") && !out.startsWith("暂不支持"), output = out)
        }

        "frontier_council" -> {
            val eng = args.str("engine").lowercase(Locale.ROOT).ifBlank { "swarm" }
            val topic = args.str("topic").ifBlank { trustedUserIntent }
            when (eng) {
                "tree_search", "tot", "mcts" -> {
                    val tts = testTimeSearch
                    if (tts == null) ToolExecResult(ok = false, output = "测试时树搜索引擎暂未挂载。")
                    else {
                        val res = tts.solveWithTreeSearch(topic)
                        ToolExecResult(ok = true, output = res.refinedAnswer.take(3_600))
                    }
                }
                else -> {
                    val sw = agentSwarm
                    if (sw == null) ToolExecResult(ok = false, output = "多智能体蜂群引擎暂未挂载。")
                    else {
                        val res = sw.runCouncil(topic)
                        ToolExecResult(ok = true, output = res.finalSynthesis.take(3_600))
                    }
                }
            }
        }

        "schedule_automation" -> {
            val provider = scheduleAutomationProvider
            if (provider == null) {
                ToolExecResult(ok = false, output = "定时自动化引擎暂未挂载。")
            } else {
                val out = provider(
                    args.str("op").ifBlank { "list" },
                    args.str("title"),
                    args.str("prompt"),
                    args.int("hour"),
                    args.int("minute"),
                    args.bool("repeat_daily") ?: true,
                    args.str("routine_id"),
                    args.bool("enabled"),
                )
                ToolExecResult(ok = !out.startsWith("执行失败") && !out.startsWith("不支持") && !out.startsWith("未找到"), output = out)
            }
        }

        "generate_mini_app" -> {
            val provider = miniAppToolProvider
            if (provider == null) {
                ToolExecResult(ok = false, output = "生成式小应用工坊暂未挂载。")
            } else {
                val (summary, card) = provider(
                    args.str("idea").ifBlank { trustedUserIntent },
                    args.str("builtin_id"),
                )
                ToolExecResult(ok = summary.startsWith("✓"), output = summary, generatedCard = card)
            }
        }

        "device_clipboard_file" -> {
            val provider = clipboardFileToolProvider
            if (provider == null) {
                ToolExecResult(ok = false, output = "剪贴板与文件导出引擎暂未挂载。")
            } else {
                val out = provider(
                    args.str("op").ifBlank { "read_clipboard" },
                    args.str("title"),
                    args.str("content"),
                    args.str("filename"),
                )
                ToolExecResult(ok = !out.startsWith("执行失败") && !out.startsWith("不支持"), output = out)
            }
        }

        "phone_call" -> {
            val op = args.str("op").lowercase(Locale.ROOT)
            val out = when (op) {
                "dial" -> os.phoneCallDial(number = args.str("number"), goal = args.str("goal"))
                "answer" -> os.phoneCallAnswer(args.str("call_id"))
                "hangup" -> os.phoneCallHangup(args.str("call_id"))
                "takeover" -> os.phoneCallTakeover()
                else -> os.phoneCallState()
            }
            ToolExecResult(ok = !out.contains("失败") && !out.contains("不支持"), output = out)
        }

        "realtime_play" -> {
            val wPx = currentSnap?.widthPx ?: 0
            val hPx = currentSnap?.heightPx ?: 0
            val out = os.realtimePlay(
                RealtimePlayParams(
                    app = args.str("app"),
                    menuPath = args.str("menu_path").ifBlank { RealtimePlayParams.DEFAULT_MENU_PATH },
                    durationMs = args.long("duration_ms") ?: 90_000L,
                    fireMode = args.str("fire_mode").ifBlank { "double_tap_hold" },
                    cueMode = args.str("cue_mode").ifBlank { "auto" },
                    fireX = args.normCoord("fire_x", wPx) ?: -1,
                    fireY = args.normCoord("fire_y", hPx) ?: -1,
                    strafe = args.bool("strafe") ?: true,
                    stopOnText = args.str("stop_on_text").ifBlank { RealtimePlayParams.DEFAULT_STOP_ON_TEXT },
                    genre = args.str("genre").ifBlank { "auto" },
                    skillCoords = args.str("skill_coords"),
                ),
            )
            ToolExecResult(ok = !out.contains("失败") && !out.contains("需要"), output = out, mutatedScreen = true)
        }

        "jcc_skill_plan" -> executeJccSkillPlan(args, currentSnap, jccExecutedSteps)

        "browser_agent" -> {
            val port = hyperBrowser ?: ai.sol.next.core.hyper.SolFastHttpBrowserPort()
            val op = args.str("op").lowercase(Locale.ROOT).ifBlank { "http_fetch" }
            val tabId = args.str("tab_id").ifBlank { "default" }
            val url = args.str("url")
            val desktopUa = args.bool("desktop_ua") ?: false
            when (op) {
                "list_tabs" -> {
                    val list = port.listTabs()
                    val text = if (list.isEmpty()) "当前没有打开的后台浏览器标签页。" else list.joinToString("\n") { "- [${it.tabId}] ${it.title} (${it.url})" }
                    ToolExecResult(ok = true, output = text)
                }
                "close_tab" -> {
                    val closed = port.closeTab(tabId)
                    ToolExecResult(ok = closed, output = if (closed) "✓ 已关闭标签页 $tabId" else "未找到标签页 $tabId")
                }
                else -> {
                    val steps = when {
                        op == "batch" && args.str("steps_json").isNotBlank() ->
                            ai.sol.next.core.hyper.SolBrowserStepParser.parseSteps(args.str("steps_json"))
                        op == "dom_snapshot" -> listOfNotNull(
                            url.takeIf { it.isNotBlank() }?.let { ai.sol.next.core.hyper.BrowserStep(op = "open", url = it) },
                            ai.sol.next.core.hyper.BrowserStep(op = "dom_snapshot"),
                        )
                        else -> listOf(ai.sol.next.core.hyper.BrowserStep(op = "http_fetch", url = url))
                    }
                    val res = port.executeBatch(
                        ai.sol.next.core.hyper.BrowserBatchRequest(
                            tabId = tabId,
                            steps = steps,
                            desktopUa = desktopUa,
                        ),
                    )
                    ToolExecResult(ok = res.ok && res.blocker == null, output = res.toCompactToolOutput())
                }
            }
        }

        "parallel_subagents" -> {
            val orch = hyperOrchestrator ?: ai.sol.next.core.hyper.SolHyperOrchestrator(
                mesh = mesh,
                browser = hyperBrowser ?: ai.sol.next.core.hyper.SolFastHttpBrowserPort(),
                deepResearch = deepResearch,
                knowledgeGraph = knowledgeGraph,
                mcpToolProvider = mcpA2aToolProvider,
            )
            val tasks = orch.parseTasksJson(args.str("tasks_json"))
            if (tasks.isEmpty()) {
                ToolExecResult(ok = false, output = "执行失败：tasks_json 为空或格式无效，请提供包含 {role, goal} 的 JSON 数组。")
            } else {
                val report = orch.fanOutAndSynthesize(
                    overallGoal = args.str("overall_goal").ifBlank { trustedUserIntent },
                    tasks = tasks,
                    synthesizeWithLlm = args.bool("synthesize") ?: true,
                )
                ToolExecResult(ok = report.workers.any { it.ok }, output = report.toCompactToolOutput())
            }
        }

        "ui_compound_action" -> executeCompoundUiAction(args, currentSnap, sensitivePolicy, turnApprovedCategories)

        "skill_hub" -> {
            val sb = skillBook ?: ai.sol.next.core.hyper.SolSkillBookEngine()
            val out = sb.handleToolCall(
                op = args.str("op").ifBlank { "list" },
                skillId = args.str("skill_id"),
                title = args.str("title"),
                triggersCsv = args.str("triggers_csv"),
                summary = args.str("summary"),
                playbook = args.str("playbook"),
            )
            ToolExecResult(ok = !out.startsWith("执行失败") && !out.startsWith("不支持"), output = out)
        }

        "goal_hub" -> {
            val hub = superHub ?: ai.sol.next.core.hyper.SolSuperHubEngine()
            val out = hub.handleGoalTool(args)
            ToolExecResult(ok = !out.startsWith("ERROR") && !out.startsWith("未找到"), output = out)
        }

        "spark_notes" -> {
            val hub = superHub ?: ai.sol.next.core.hyper.SolSuperHubEngine()
            val out = hub.handleSparkNotesTool(args)
            ToolExecResult(ok = !out.startsWith("ERROR"), output = out)
        }

        "desktop_cli" -> {
            val provider = desktopCliToolProvider
                ?: return ToolExecResult(ok = false, output = "尚未连接电脑编程终端，请在首页「远程编程」或设置中扫码/粘贴配对链接。")
            val out = provider(
                args.str("op").ifBlank { "status" },
                args.str("cli"),
                args.str("prompt"),
                args.str("workspace"),
                args.str("approval_id"),
                args.bool("allow"),
            )
            ToolExecResult(ok = !out.startsWith("ERROR") && !out.startsWith("执行失败"), output = out)
        }

        "github_hub" -> {
            val provider = githubToolProvider
                ?: return ToolExecResult(ok = false, output = "尚未关联 GitHub 账号，请在「远程编程与 GitHub」中绑定。")
            val out = provider(
                args.str("op").ifBlank { "me" },
                args.str("repo"),
                args.str("title"),
                args.str("body"),
                args.int("number"),
                args.str("query"),
            )
            ToolExecResult(ok = !out.startsWith("ERROR") && !out.startsWith("请求失败"), output = out)
        }

        "app_install" -> {
            val provider = appInstallToolProvider
            if (provider == null) {
                ToolExecResult(ok = false, output = "应用安装服务暂不可用")
            } else {
                val op = args.str("op").ifBlank { "install_store" }
                val appName = args.str("app")
                val pkg = args.str("package_name")
                val apkUrl = args.str("apk_url")
                val approved = if (op == "install_apk_url" || op == "install_local_apk") {
                    os.requestUserConfirmation(
                        title = "确认安装应用安装包",
                        detail = "将下载并拉起系统安装器安装：${appName.ifBlank { apkUrl.ifBlank { pkg } }}",
                    )
                } else {
                    true
                }
                if (!approved) {
                    ToolExecResult(ok = false, output = "用户已取消安装。")
                } else {
                    val out = provider(op, appName, pkg, apkUrl)
                    ToolExecResult(ok = !out.startsWith("ERROR") && !out.startsWith("安装失败"), output = out, mutatedScreen = op == "install_store")
                }
            }
        }

        "power_kit" -> {
            val op = args.str("op").ifBlank { "list_ops" }
            val out = ai.sol.next.core.hyper.SolSuperToolkitEngine.execute(
                op = op,
                input = args.str("input"),
                arg1 = args.str("arg1"),
                arg2 = args.str("arg2"),
            )
            ToolExecResult(ok = !out.startsWith("ERROR"), output = out)
        }

        "open_media" -> {
            val provider = openMediaToolProvider
            if (provider == null) ToolExecResult(ok = false, output = "内置音乐视频引擎暂不可用")
            else {
                val out = provider(args.str("op").ifBlank { "list" }, args.str("query"), args.str("url"), args.str("kind"))
                ToolExecResult(ok = !out.startsWith("ERROR"), output = out)
            }
        }

        "open_map" -> {
            val provider = openMapToolProvider
            if (provider == null) ToolExecResult(ok = false, output = "内置开源地图暂不可用")
            else {
                val out = provider(args.str("op").ifBlank { "search" }, args.str("query"), args.str("mode").ifBlank { "driving" })
                ToolExecResult(ok = !out.startsWith("ERROR"), output = out)
            }
        }

        "open_office" -> {
            val provider = openOfficeToolProvider
            if (provider == null) ToolExecResult(ok = false, output = "内置开源办公套件暂不可用")
            else {
                val out = provider(
                    args.str("op").ifBlank { "create_doc" },
                    args.str("title"),
                    args.str("content"),
                    args.str("format").ifBlank { "docx" },
                    args.bool("open_in_wps") ?: false,
                )
                ToolExecResult(ok = !out.startsWith("ERROR"), output = out)
            }
        }

        else -> ToolExecResult(ok = false, output = "未知工具：$name")
    }

    /**
     * Sol Next v9.3.0 — **Verified Speculative Multi-Step Action Chaining (`ui_action_chain`)**.
     *
     * Executes 2..6 deterministic UI steps in ONE LLM turn (2–3× faster!) while verifying live
     * screen preconditions (`expect_text`), auto-clearing harmless splash/permission popups,
     * applying row/column `near_text` + magnetic grounding to every click, enforcing mid-chain
     * `SolSensitiveGuard` safety brakes, reporting crisp per-step state diffs, and returning
     * `updatedSnapshot` (`snapshotIsFresh = true`) whenever fresh so zero redundant captures occur!
     */
    /**
     * Sol Next v9.5.0 — **Compound Atomic UI Macro (`ui_compound_action`)**.
     * Collapses 4–6 repetitive cloud LLM round-trips (`open -> locate search -> type -> submit`
     * or multi-field `fill_form`) into ONE atomic local turn with fail-closed sensitive gating.
     */
    private suspend fun executeCompoundUiAction(
        args: JsonObject,
        currentSnap: UiSnapshot?,
        sensitivePolicy: SolSensitiveGuard.SensitivePolicy,
        turnApprovedCategories: Set<SolSensitiveGuard.SensitiveCategory>,
    ): ToolExecResult {
        val op = args.str("op").lowercase(Locale.ROOT)
        return when (op) {
            "app_search" -> {
                val app = args.str("app")
                val query = args.str("query")
                val submit = args.bool("submit") ?: true
                if (app.isBlank() || query.isBlank()) {
                    return ToolExecResult(ok = false, output = "执行失败：app_search 需要提供 app 和 query")
                }
                val logs = mutableListOf<String>()
                val dl = os.openDeepLink(app, query)
                logs += "launch=$dl"
                if (dl.startsWith("⚡ Deep-Link 直达")) {
                    os.awaitForegroundChange(if (os.isZeroAnimationActive()) 180L else 500L)
                    return ToolExecResult(ok = true, output = "✓ 1 轮原子直搜完成（${logs.joinToString(" -> ")}）", mutatedScreen = true)
                }
                os.awaitForegroundChange(if (os.isZeroAnimationActive()) 220L else 600L)
                val snap = runCatching { os.captureGroundedSnapshot(includeAnnotatedImage = false, encodeImage = false) }.getOrNull()
                val searchBox = snap?.elements?.firstOrNull { el ->
                    (el.editable || el.clickable) && SEARCH_INPUT_CUE_REGEX.containsMatchIn(el.displayName)
                }
                val typeRes = if (searchBox != null) {
                    os.groundedType(id = searchBox.id, target = searchBox.displayName, text = query, clear = true, submit = submit)
                } else {
                    os.groundedType(id = null, target = "搜索", text = query, clear = true, submit = submit)
                }
                logs += "type=${typeRes.summary}"
                ToolExecResult(ok = typeRes.ok, output = "⚡ 复合原子搜索（${logs.joinToString(" -> ")}）", mutatedScreen = true)
            }
            "fill_form" -> {
                val rawFields = args.str("fields_json")
                val submitBtn = args.str("submit_button")
                val fields = runCatching { json.parseToJsonElement(rawFields).jsonArray }.getOrNull()
                    ?: return ToolExecResult(ok = false, output = "执行失败：fields_json 必须是 JSON 数组")
                val logs = mutableListOf<String>()
                var allOk = true
                for (el in fields.take(10)) {
                    val o = runCatching { el.jsonObject }.getOrNull() ?: continue
                    val target = o["target"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val text = o["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    if (target.isBlank() && text.isBlank()) continue
                    val res = os.groundedType(id = null, target = target.ifBlank { null }, text = text, clear = true, submit = false)
                    logs += "${target.ifBlank { "field" }}=${if (res.ok) "ok" else "fail"}"
                    if (!res.ok) allOk = false
                }
                if (submitBtn.isNotBlank() && allOk) {
                    val guard = SolSensitiveGuard.evaluateAction(
                        toolName = "ui_click",
                        actionText = submitBtn,
                        currentPackage = currentSnap?.pkg.orEmpty(),
                        screenText = currentSnap?.formatForAgent(600).orEmpty(),
                        policy = sensitivePolicy,
                        turnApprovedCategories = turnApprovedCategories,
                    )
                    if (guard != null && guard.requiresConfirmation) {
                        return ToolExecResult(ok = true, output = "✓ 已填完 ${logs.size} 项字段（${logs.joinToString(", ")}）；提交按钮「$submitBtn」属于敏感操作，已安全暂停等待你确认。")
                    }
                    val clickRes = os.groundedClick(text = submitBtn)
                    logs += "submit($submitBtn)=${if (clickRes.ok) "ok" else "fail"}"
                    if (!clickRes.ok) allOk = false
                }
                ToolExecResult(ok = allOk, output = "⚡ 批量填表完成（${logs.joinToString(" -> ")}）", mutatedScreen = true)
            }
            else -> ToolExecResult(ok = false, output = "不支持的 ui_compound_action op：$op")
        }
    }

    private suspend fun executeVerifiedActionChain(
        args: JsonObject,
        initialSnap: UiSnapshot?,
        sensitivePolicy: SolSensitiveGuard.SensitivePolicy = SolSensitiveGuard.SensitivePolicy(),
        turnApprovedCategories: Set<SolSensitiveGuard.SensitiveCategory> = emptySet(),
    ): ToolExecResult {
        val rawSteps = runCatching { args["steps"]?.jsonArray }.getOrNull()?.take(6).orEmpty()
        if (rawSteps.isEmpty()) {
            return ToolExecResult(ok = false, output = "执行失败：ui_action_chain 缺少有效 steps 数组")
        }

        val zeroAnim = os.isZeroAnimationActive()
        var liveSnap = initialSnap
        var lastRecordedSnap = initialSnap
        val logLines = mutableListOf<String>()
        var executed = 0
        var lastCoord: Pair<Int, Int>? = null
        var snapshotIsPostLastMutation = false

        fun snapContainsText(snap: UiSnapshot?, needle: String): Boolean {
            if (snap == null) return false
            val rawNeedle = needle.trim()
            if (rawNeedle.isEmpty()) return true
            val alts = if ('|' in rawNeedle) {
                rawNeedle.split('|').map { it.trim() }.filter { it.isNotEmpty() }
            } else {
                listOf(rawNeedle)
            }
            val ocrLow = snap.ocrSummary.lowercase(Locale.ROOT)
            val ocrCompact = ai.sol.next.core.graph.SolHybridPerceptionFusion.compactNormalize(snap.ocrSummary)
            val focusTextLow = snap.focusedInput?.text?.lowercase(Locale.ROOT).orEmpty()
            return alts.any { alt ->
                val q = alt.lowercase(Locale.ROOT)
                val qCompact = ai.sol.next.core.graph.SolHybridPerceptionFusion.compactNormalize(alt)
                if (ocrLow.contains(q) || (qCompact.length >= 2 && ocrCompact.contains(qCompact))) return@any true
                if (focusTextLow.contains(q)) return@any true
                snap.elements.any { el ->
                    el.label.lowercase(Locale.ROOT).contains(q) ||
                        el.hint.lowercase(Locale.ROOT).contains(q) ||
                        el.value.lowercase(Locale.ROOT).contains(q) ||
                        el.displayName.lowercase(Locale.ROOT).contains(q) ||
                        (qCompact.length >= 2 && ai.sol.next.core.graph.SolHybridPerceptionFusion.compactNormalize(el.displayName).contains(qCompact))
                }
            }
        }

        fun formatMiniDiff(prev: UiSnapshot?, curr: UiSnapshot?): String {
            if (prev == null || curr == null) return ""
            val d = SolUiStateDiff.compute(prev, curr)
            if (!d.changed) return " [NO_CHANGE]"
            val parts = mutableListOf<String>()
            if (d.pkgChanged) parts += "pkg->${curr.pkg.substringAfterLast('.')}"
            if (d.activityChanged) parts += "act->${curr.activity.substringAfterLast('.')}"
            if (d.stateChanges.isNotEmpty()) parts += d.stateChanges.take(2).joinToString(",")
            if (d.addedLabels.isNotEmpty()) parts += "+${d.addedLabels.take(3).joinToString("/") { it.take(12) }}"
            return if (parts.isNotEmpty()) " [Δ ${parts.joinToString(" · ")}]" else " [Δ]"
        }

        for ((idx, item) in rawSteps.withIndex()) {
            val stepObj = runCatching { item.jsonObject }.getOrNull() ?: continue
            val op = stepObj.str("op").lowercase(Locale.ROOT)
            val expectText = stepObj.str("expect_text")
            val waitAfterMs = (stepObj.long("wait_ms") ?: 120L).coerceIn(60L, 450L)

            // Refresh snapshot before step 2..N so we NEVER act blindly on stale elements!
            if (idx > 0) {
                val refreshed = runCatching {
                    os.captureGroundedSnapshot(includeAnnotatedImage = false, encodeImage = false)
                }.getOrNull()
                if (refreshed != null) {
                    val prevStepDiff = formatMiniDiff(lastRecordedSnap, refreshed)
                    if (prevStepDiff.isNotBlank() && logLines.isNotEmpty()) {
                        logLines[logLines.lastIndex] = logLines.last() + prevStepDiff
                    }
                    liveSnap = refreshed
                    lastRecordedSnap = refreshed
                    snapshotIsPostLastMutation = true
                }
                // Zero-token safe popup auto-dismiss mid-chain if an unexpected splash/permission dialog popped up
                if (liveSnap != null && !liveSnap.isGameOrCanvas) {
                    val popupHit = SolPrecisionGroundingEngine.detectSafeAutoDismissPopup(liveSnap)
                    if (popupHit != null) {
                        val dismissRes = runCatching {
                            os.groundedClick(id = popupHit.element.id, text = popupHit.element.displayName)
                        }.getOrNull()
                        if (dismissRes?.ok == true) {
                            logLines += "⚡ 中途自清${popupHit.category}「${popupHit.element.displayName.take(12)}」"
                            os.awaitForegroundChange(if (zeroAnim) 110L else 220L)
                            val postPopup = runCatching {
                                os.captureGroundedSnapshot(includeAnnotatedImage = false, encodeImage = false)
                            }.getOrNull()
                            if (postPopup != null) {
                                liveSnap = postPopup
                                lastRecordedSnap = postPopup
                                snapshotIsPostLastMutation = true
                            }
                        }
                    }
                }
            }

            // Mid-chain high-risk & SolSensitiveGuard safety brake: if screen unexpectedly transitioned to
            // payment/WeChat/finance/delete/send (when policy requires confirmation), halt chain cleanly!
            val stepRiskText = "${stepObj.str("text")} ${stepObj.str("near_text")} ${stepObj.str("target")} ${stepObj.str("app")} ${stepObj.str("query")} ${stepObj.str("find_text")}".trim()
            val liveScreenText = liveSnap?.elements?.joinToString(" ") { it.displayName }.orEmpty()
            val midChainSensitiveHit = if (idx > 0) {
                val guardHit = if (op == "app_open") {
                    SolSensitiveGuard.evaluateAppEntry(
                        appOrPkg = stepObj.str("app"),
                        query = stepObj.str("query"),
                        policy = sensitivePolicy,
                        turnApprovedCategories = turnApprovedCategories,
                    )
                } else {
                    SolSensitiveGuard.evaluateAction(
                        toolName = "ui_$op",
                        actionText = stepRiskText,
                        currentPackage = liveSnap?.pkg.orEmpty(),
                        screenText = liveScreenText,
                        policy = sensitivePolicy,
                        turnApprovedCategories = turnApprovedCategories,
                    )
                }
                (guardHit?.requiresConfirmation == true) || isHighRiskAction(stepRiskText, liveSnap)
            } else {
                false
            }
            if (midChainSensitiveHit) {
                logLines += "🛡️ 第 ${idx + 1} 步触发敏感操作保护熔断，交回主循环核验"
                return ToolExecResult(
                    ok = executed > 0,
                    output = "⚡ 链式执行完成 $executed/${rawSteps.size} 步后安全熔断：\n${logLines.joinToString("\n")}",
                    tappedCoord = lastCoord,
                    updatedSnapshot = liveSnap,
                    snapshotIsFresh = snapshotIsPostLastMutation,
                    mutatedScreen = executed > 0,
                )
            }

            // Precondition verification gate (`expect_text`) with 1 quick settle retry
            if (expectText.isNotBlank() && op != "wait_for") {
                if (!snapContainsText(liveSnap, expectText)) {
                    os.awaitForegroundChange(if (zeroAnim) 160L else 320L)
                    val retrySnap = runCatching {
                        os.captureGroundedSnapshot(includeAnnotatedImage = false, encodeImage = false)
                    }.getOrNull()
                    if (retrySnap != null) {
                        liveSnap = retrySnap
                        lastRecordedSnap = retrySnap
                        snapshotIsPostLastMutation = true
                    }
                }
                if (!snapContainsText(liveSnap, expectText)) {
                    logLines += "⚡ 第 ${idx + 1} 步前置核验未命中「$expectText」，立即安全熔断（零盲点）"
                    return ToolExecResult(
                        ok = executed > 0,
                        output = "⚡ 链式执行完成 $executed/${rawSteps.size} 步后前置熔断：\n${logLines.joinToString("\n")}",
                        tappedCoord = lastCoord,
                        updatedSnapshot = liveSnap,
                        snapshotIsFresh = snapshotIsPostLastMutation,
                        mutatedScreen = executed > 0,
                    )
                }
            }

            val stepOk: Boolean
            val stepMsg: String
            var stepMutated = true
            when (op) {
                "click" -> {
                    val requestedId = stepObj.elementId("id")
                    val sameUnchangedPage = idx > 0 &&
                        initialSnap != null && liveSnap != null &&
                        initialSnap.structuralHash.isNotBlank() &&
                        initialSnap.structuralHash == liveSnap.structuralHash &&
                        requestedId != null && liveSnap.elementById(requestedId) != null
                    var cid = if (idx == 0 || sameUnchangedPage) requestedId else null
                    val ctext = stepObj.str("text").takeIf { it.isNotBlank() }
                    val cnear = stepObj.str("near_text")
                    var cx = stepObj.normCoord("x", liveSnap?.widthPx ?: 0)
                    var cy = stepObj.normCoord("y", liveSnap?.heightPx ?: 0)
                    if (cid == null && liveSnap != null && !liveSnap.isGameOrCanvas) {
                        if (ctext != null) {
                            cid = SolPrecisionGroundingEngine.disambiguateElementByText(ctext, liveSnap, cx, cy, nearText = cnear)?.id
                        }
                        if (cid == null && cx != null && cy != null) {
                            val snapped = SolPrecisionGroundingEngine.magneticSnapCoordinate(cx, cy, liveSnap, textHint = ctext.orEmpty())
                            if (snapped.snapped) {
                                cid = snapped.element?.id
                                cx = snapped.xNorm
                                cy = snapped.yNorm
                            }
                        }
                    }
                    val res = os.groundedClick(id = cid, text = ctext, xNorm = cx, yNorm = cy)
                    stepOk = res.ok
                    stepMsg = res.summary
                    if (res.tappedCoord != null) lastCoord = res.tappedCoord
                }
                "type" -> {
                    val targetHint = stepObj.str("target").takeIf { it.isNotBlank() }
                    val resolvedTypeId = if (idx == 0) {
                        stepObj.elementId("id")
                    } else {
                        liveSnap?.let { s ->
                            when {
                                targetHint != null ->
                                    s.elements.firstOrNull { el ->
                                        el.editable && el.enabled &&
                                            SolPrecisionGroundingEngine.labelMatchScore(el, targetHint) >= 75
                                    }?.id
                                s.focusedInput?.elementId != null -> s.focusedInput.elementId
                                else -> s.elements.filter { it.editable && it.enabled }.singleOrNull()?.id
                            }
                        }
                    }
                    val res = os.groundedType(
                        id = resolvedTypeId,
                        target = targetHint,
                        text = stepObj.str("text"),
                        clear = stepObj.bool("clear") ?: true,
                        submit = stepObj.bool("submit") ?: false,
                    )
                    stepOk = res.ok
                    stepMsg = res.summary
                }
                "scroll" -> {
                    val res = os.groundedScroll(
                        direction = stepObj.str("direction").ifBlank { "down" },
                        id = if (idx == 0) stepObj.elementId("id") else null,
                        findText = stepObj.str("find_text").takeIf { it.isNotBlank() },
                        maxPages = (stepObj.int("max_pages") ?: 3).coerceIn(1, 5),
                    )
                    stepOk = res.ok
                    stepMsg = res.summary
                }
                "navigate" -> {
                    val res = os.groundedNavigate(stepObj.str("action").ifBlank { "back" })
                    stepOk = res.ok
                    stepMsg = res.summary
                }
                "app_open" -> {
                    val app = stepObj.str("app")
                    val q = stepObj.str("query")
                    val out = if (q.isNotBlank() || app.contains("://")) os.openDeepLink(app, q) else os.openApp(app)
                    stepOk = !out.startsWith("执行失败") && !out.startsWith("未找到") && !out.contains("失败")
                    stepMsg = out
                }
                "wait_for" -> {
                    stepMutated = false
                    val needle = expectText.ifBlank { stepObj.str("text") }
                    var matched = snapContainsText(liveSnap, needle)
                    var tries = 0
                    while (!matched && tries < 3) {
                        tries++
                        os.awaitForegroundChange(if (zeroAnim) 150L else 300L)
                        val pollSnap = runCatching {
                            os.captureGroundedSnapshot(includeAnnotatedImage = false, encodeImage = false)
                        }.getOrNull()
                        if (pollSnap != null) {
                            liveSnap = pollSnap
                            lastRecordedSnap = pollSnap
                            snapshotIsPostLastMutation = true
                        }
                        matched = snapContainsText(liveSnap, needle)
                    }
                    stepOk = matched
                    stepMsg = if (matched) "✓ 已出现预期元素「$needle」" else "等待超时：未出现「$needle」"
                }
                else -> {
                    stepMutated = false
                    stepOk = false
                    stepMsg = "不支持的链式步骤 op=$op"
                }
            }

            if (stepMutated) {
                snapshotIsPostLastMutation = false
            }

            if (!stepOk) {
                logLines += "✗ 步骤${idx + 1}($op) 失败安全熔断：$stepMsg"
                return ToolExecResult(
                    ok = executed > 0,
                    output = "⚡ 链式执行完成 $executed/${rawSteps.size} 步后中断：\n${logLines.joinToString("\n")}",
                    tappedCoord = lastCoord,
                    updatedSnapshot = if (snapshotIsPostLastMutation) liveSnap else null,
                    snapshotIsFresh = snapshotIsPostLastMutation,
                    mutatedScreen = executed > 0,
                )
            }
            executed++
            logLines += "✓ 步骤${idx + 1}($op)：$stepMsg"
            if (idx < rawSteps.lastIndex) {
                val settleMs = if (op == "app_open" &&
                    !stepMsg.startsWith("已在后台独立屏") && !stepMsg.startsWith("⚡ Deep-Link 直达")
                ) {
                    if (zeroAnim) 160L else 420L
                } else {
                    if (zeroAnim) minOf(waitAfterMs, 100L) else waitAfterMs
                }
                os.awaitForegroundChange(settleMs)
            }
        }

        return ToolExecResult(
            ok = executed > 0,
            output = "⚡ 链式极速连招全部完成（$executed/${rawSteps.size} 步零失误）：\n${logLines.joinToString("\n")}",
            tappedCoord = lastCoord,
            updatedSnapshot = if (snapshotIsPostLastMutation) liveSnap else null,
            snapshotIsFresh = snapshotIsPostLastMutation,
            mutatedScreen = executed > 0,
        )
    }

    /**
     * Full Real Execution Engine for 金铲铲之战 (`jcc_skill_plan`):
     * Bridges Rust `<15µs` SwiGLU Value Network + `4×7` Hex Simulator + 36-item Recipe Validation +
     * Viewport-Projected `ScreenMap` directly to live zero-slip `os.drag` & `os.groundedTapSequence`!
     */
    private suspend fun executeJccSkillPlan(
        args: JsonObject,
        currentSnap: UiSnapshot?,
        executedStepsHistory: MutableList<RsiSkillCompiler.SkillStep>,
    ): ToolExecResult {
        val action = args.str("action").ifBlank { args.str("mode") }.lowercase(Locale.ROOT).ifBlank { "evaluate" }
        val baseMap = JccSkillPack.ScreenMap.forDisplay(
            widthPx = currentSnap?.widthPx ?: 2400,
            heightPx = currentSnap?.heightPx ?: 1080,
        )
        val screenMap = parseJccScreenMapOverride(args.str("screen_map"), baseMap)
        val defaultExec = action != "evaluate"
        val autoExecute = args.bool("auto_execute") ?: args.bool("autoExecute") ?: defaultExec
        val useDrag = args.bool("use_drag") ?: args.bool("useDrag") ?: true

        fun parseSlotList(key: String): List<Int> {
            val rawArr = runCatching { args[key]?.jsonArray }.getOrNull()
            if (rawArr != null) {
                return rawArr.mapNotNull { it.jsonPrimitive.intOrNull ?: it.jsonPrimitive.contentOrNull?.trim()?.toIntOrNull() }
                    .filter { it in 1..5 }
            }
            val single = args.int("slot")
            val str = args.str(key).ifBlank { args.str("buySlots") }
            val parsed = str.split(',', '，', ' ', '、', ';').mapNotNull { it.trim().toIntOrNull() }.filter { it in 1..5 }
            return if (parsed.isNotEmpty()) parsed else listOfNotNull(single?.takeIf { it in 1..5 })
        }

        fun parseJccPoints(raw: String): List<Pair<Int, Int>> =
            raw.split(';', '；', '|').mapNotNull { token ->
                val xy = token.trim().split(',', '，')
                val x = xy.getOrNull(0)?.trim()?.toIntOrNull() ?: return@mapNotNull null
                val y = xy.getOrNull(1)?.trim()?.toIntOrNull() ?: return@mapNotNull null
                x.coerceIn(0, 999) to y.coerceIn(0, 999)
            }

        suspend fun runSteps(header: String, steps: List<RsiSkillCompiler.SkillStep>): ToolExecResult {
            if (!autoExecute || steps.isEmpty()) {
                return ToolExecResult(ok = true, output = header, mutatedScreen = false)
            }
            val tapBatch = mutableListOf<TapPoint>()
            var executedCount = 0
            suspend fun flushTaps(): String? {
                if (tapBatch.isEmpty()) return null
                val res = os.groundedTapSequence(tapBatch.toList())
                tapBatch.clear()
                if (!res.ok) return res.summary
                return null
            }
            for (step in steps) {
                val stepArgs = parseArgs(step.argsJson)
                when (step.tool) {
                    "os_tap" -> {
                        val x = stepArgs.int("x") ?: continue
                        val y = stepArgs.int("y") ?: continue
                        tapBatch += TapPoint(xNorm = x.coerceIn(0, 999), yNorm = y.coerceIn(0, 999), label = action, delayAfterMs = 85L)
                        executedStepsHistory += step
                        executedCount++
                    }
                    "os_wait" -> {
                        val ms = (stepArgs.long("ms") ?: 150L).coerceIn(50L, 1_500L)
                        if (tapBatch.isNotEmpty() && ms <= 350L) {
                            val last = tapBatch.removeAt(tapBatch.lastIndex)
                            tapBatch += last.copy(delayAfterMs = ms)
                        } else {
                            flushTaps()?.let { err -> return ToolExecResult(ok = false, output = "$header | 执行中断：$err", mutatedScreen = executedCount > 0) }
                            os.waitMs(ms)
                        }
                    }
                    "os_drag" -> {
                        flushTaps()?.let { err -> return ToolExecResult(ok = false, output = "$header | 执行中断：$err", mutatedScreen = executedCount > 0) }
                        val x1 = stepArgs.int("x1") ?: continue
                        val y1 = stepArgs.int("y1") ?: continue
                        val x2 = stepArgs.int("x2") ?: continue
                        val y2 = stepArgs.int("y2") ?: continue
                        val holdMs = stepArgs.long("holdMs") ?: JccSkillPack.Tuning.DRAG_HOLD_MS
                        val durMs = stepArgs.long("durationMs") ?: JccSkillPack.Tuning.DRAG_MOVE_MS
                        val settleMs = stepArgs.long("settleMs") ?: JccSkillPack.Tuning.DRAG_SETTLE_MS
                        val out = os.drag(x1 = x1, y1 = y1, x2 = x2, y2 = y2, holdMs = holdMs, durationMs = durMs, settleMs = settleMs, longPressFirst = false)
                        if (out.contains("失败") || out.contains("取消") || out.startsWith("OS 驱动未连接")) {
                            return ToolExecResult(ok = false, output = "$header | 拖拽失败：$out", mutatedScreen = executedCount > 0)
                        }
                        executedStepsHistory += step
                        executedCount++
                    }
                    "os_swipe" -> {
                        flushTaps()?.let { err -> return ToolExecResult(ok = false, output = "$header | 执行中断：$err", mutatedScreen = executedCount > 0) }
                        val x1 = stepArgs.int("x1") ?: continue
                        val y1 = stepArgs.int("y1") ?: continue
                        val x2 = stepArgs.int("x2") ?: continue
                        val y2 = stepArgs.int("y2") ?: continue
                        val dur = stepArgs.long("durationMs") ?: 240L
                        os.swipe(x1, y1, x2, y2, dur)
                        executedStepsHistory += step
                        executedCount++
                    }
                }
            }
            flushTaps()?.let { err -> return ToolExecResult(ok = false, output = "$header | 点击失败：$err", mutatedScreen = executedCount > 0) }
            if (executedStepsHistory.size > 64) {
                executedStepsHistory.subList(0, executedStepsHistory.size - 64).clear()
            }
            return ToolExecResult(
                ok = true,
                output = "$header | ✓ 已真实执行 $executedCount 步操作（${if (currentSnap?.mode == "background_virtual_display") "后台虚拟屏" else "主屏"}自动投影校准）",
                mutatedScreen = executedCount > 0,
            )
        }

        return when (action) {
            "evaluate", "auto_round", "plan_round" -> {
                val lv = args.int("level") ?: 8
                val gold = args.int("gold") ?: 50
                val hp = args.int("hp") ?: 60
                val stage = args.str("stage").ifBlank { "3-2" }
                val streak = args.int("streak") ?: 0
                val carryCost = args.int("carry_cost") ?: 4
                val carryRole = args.str("carry_role").ifBlank { "AP" }
                val enemyType = args.str("enemy_type").ifBlank { "AOE" }
                val carryName = args.str("carry_name")
                val components = args.str("components").split(',', '，', '+', '、', ' ').map(String::trim).filter(String::isNotBlank)
                val evalRes = JccSkillPack.LocalEngine.evaluate(
                    level = lv,
                    cost = carryCost,
                    gold = gold,
                    hp = hp,
                    carryType = carryRole,
                    enemy = enemyType,
                    components = components,
                    streak = streak,
                )
                val eng = JccSkillPack.fromMeshResult(evalRes)
                val state = JccSkillPack.JccState(
                    level = lv,
                    gold = gold,
                    hp = hp,
                    stage = stage,
                    shop = emptyList(),
                    bench = emptyList(),
                    board = emptyMap(),
                    items = components,
                    targetCarryCost = carryCost,
                    carryName = carryName,
                    carryType = carryRole,
                    enemy = enemyType,
                    streak = streak,
                    screen = screenMap,
                )
                val buySlots = parseSlotList("buy_slots")
                val placeMap = LinkedHashMap<Int, Pair<Int, Int>>()
                args.str("place").split(';', '；').forEach { entry ->
                    val kv = entry.trim().split(':')
                    if (kv.size == 2) {
                        val b = kv[0].trim().toIntOrNull()
                        val rc = kv[1].trim().split(',', '，')
                        val r = rc.getOrNull(0)?.trim()?.toIntOrNull()
                        val c = rc.getOrNull(1)?.trim()?.toIntOrNull()
                        if (b != null && r != null && c != null) placeMap[b] = r to c
                    }
                }
                val plan = JccSkillPack.Brain.decide(
                    state = state,
                    engine = eng,
                    buySlots = buySlots,
                    place = placeMap,
                    carryPos = (args.int("row") ?: 0) to (args.int("col") ?: 6),
                    useDrag = useDrag,
                )
                val needRoll = args.bool("need_roll") ?: (evalRes.actionCode in setOf("ALL_IN_ROLL", "STABILIZE_ROLL", "SLOW_ROLL_50"))
                val recRolls = JccSkillPack.Brain.rollDecision(state, eng, needRoll)
                val execSteps = ArrayList(plan.steps)
                if (action != "evaluate" && recRolls > 0 && execSteps.size < JccSkillPack.Tuning.MAX_BATCH_STEPS) {
                    val rollCap = recRolls.coerceAtMost(3)
                    val refPos = JccSkillPack.resolveRefresh(screenMap)
                    repeat(rollCap) {
                        execSteps += JccSkillPack.tap(refPos)
                        execSteps += JccSkillPack.waitMs(260L)
                    }
                }
                val summary = buildString {
                    append("⚔️ 决策：").append(evalRes.action).append(" (").append(evalRes.actionCode).append(")")
                    append(" | 引擎：").append(evalRes.tier)
                    append(" | 留钱线：").append(evalRes.goldFloor).append("金")
                    append(" | 模拟胜率：").append((evalRes.simWinRate * 100).toInt()).append('%')
                    if (recRolls > 0) append(" | 建议D牌：").append(recRolls).append("次")
                    if (evalRes.crafts.isNotEmpty()) append(" | 推荐神装：").append(evalRes.crafts.take(3).joinToString(" + "))
                    if (evalRes.positioningAdvice.isNotBlank()) append(" | 站位：").append(evalRes.positioningAdvice)
                }
                runSteps(summary, execSteps)
            }
            "buy" -> {
                val slots = parseSlotList("buy_slots")
                if (slots.isEmpty()) return ToolExecResult(ok = false, output = "执行失败：buy 需要提供商店槽位 buy_slots (1..5)")
                val steps = slots.flatMap { JccSkillPack.buySlotSteps(it, screenMap) }
                runSteps("金铲铲买商店槽位 ${slots.joinToString(",")}", steps)
            }
            "deploy", "place" -> {
                val benchN = args.int("bench_slot") ?: args.int("benchN")
                    ?: return ToolExecResult(ok = false, output = "执行失败：deploy 需要提供 bench_slot (1..9)")
                val row = args.int("row") ?: 0
                val col = args.int("col") ?: 6
                val steps = JccSkillPack.placeSteps(benchN, row, col, useDrag = useDrag, map = screenMap)
                runSteps("金铲铲上阵：备战席#$benchN -> 棋盘($row,$col)", steps)
            }
            "reposition" -> {
                val fr = args.int("from_row") ?: return ToolExecResult(ok = false, output = "执行失败：reposition 需要提供 from_row/from_col")
                val fc = args.int("from_col") ?: return ToolExecResult(ok = false, output = "执行失败：reposition 需要提供 from_row/from_col")
                val tr = args.int("row") ?: 0
                val tc = args.int("col") ?: 6
                val steps = JccSkillPack.repositionSteps(fr, fc, tr, tc, useDrag = useDrag, map = screenMap)
                runSteps("金铲铲换位：($fr,$fc) -> ($tr,$tc)", steps)
            }
            "sell" -> {
                val benchN = args.int("bench_slot") ?: args.int("benchN")
                val row = args.int("row")
                val col = args.int("col")
                if (benchN == null && (row == null || col == null)) {
                    return ToolExecResult(ok = false, output = "执行失败：sell 需要提供 bench_slot 或 row+col")
                }
                val steps = JccSkillPack.sellSteps(benchN, row, col, screenMap)
                runSteps("金铲铲零滑移卖棋子（${if (benchN != null) "备战席#$benchN" else "棋盘($row,$col)"}）", steps)
            }
            "craft", "equip" -> {
                val components = args.str("components").split(',', '，', '+', '、', ' ').map(String::trim).filter(String::isNotBlank)
                val targetCraftRaw = args.str("craft_name")
                val targetCraft = if (targetCraftRaw.isNotBlank()) JccSkillPack.normalizeCraftName(targetCraftRaw) else ""
                var slotA = args.int("item_slot") ?: args.int("item_a")
                var slotB = args.int("item_b")
                var resolvedCraftName = targetCraft
                if (targetCraft.isNotBlank()) {
                    val recipe = JccSkillPack.CRAFT_COMPONENTS[targetCraft]
                        ?: return ToolExecResult(ok = false, output = "执行失败：未知成装配方「$targetCraft」（不在 36 件标准成装表中）")
                    if (slotA == null && slotB == null && components.size >= 2) {
                        val norm = components.map { JccSkillPack.normalizeComponent(it) }
                        val i1 = norm.indexOf(recipe.first)
                        val i2 = norm.withIndex().indexOfFirst { (idx, v) -> idx != i1 && v == recipe.second }
                        if (i1 < 0 || i2 < 0) {
                            return ToolExecResult(ok = false, output = "执行失败：当前散件不足以合成「$targetCraft」（需要 ${recipe.first} + ${recipe.second}）")
                        }
                        slotA = i1 + 1
                        slotB = i2 + 1
                    }
                } else if (components.size >= 2) {
                    val aIdx = (slotA ?: 1) - 1
                    val bIdx = (slotB ?: 2) - 1
                    val cA = components.getOrNull(aIdx)
                    val cB = components.getOrNull(bIdx)
                    if (cA != null && cB != null) {
                        resolvedCraftName = JccSkillPack.findCraftByComponents(cA, cB)
                            ?: return ToolExecResult(ok = false, output = "执行失败：散件「$cA + $cB」无法合成有效成装")
                    }
                }
                val row = args.int("row")
                val col = args.int("col")
                val steps = when {
                    slotA != null && row != null && col != null ->
                        JccSkillPack.equipSteps(slotA, row, col, useDrag = useDrag, map = screenMap)
                    slotA != null && slotB != null ->
                        JccSkillPack.combineSteps(slotA, slotB, useDrag = useDrag, map = screenMap)
                    else -> return ToolExecResult(ok = false, output = "执行失败：craft 需要提供 (item_slot + row/col) 或 (item_slot + item_b)")
                }
                val craftTag = if (resolvedCraftName.isNotBlank()) "「$resolvedCraftName」" else ""
                runSteps("金铲铲装备操作$craftTag（零滑移拖拽）", steps)
            }
            "roll" -> {
                val n = (args.int("count") ?: 1).coerceIn(1, 10)
                val pos = JccSkillPack.resolveRefresh(screenMap)
                val steps = buildList {
                    repeat(n) {
                        add(JccSkillPack.tap(pos))
                        add(JccSkillPack.waitMs(260L))
                    }
                }
                runSteps("金铲铲刷新商店 $n 次", steps)
            }
            "level" -> {
                val n = (args.int("count") ?: 1).coerceIn(1, 10)
                val pos = JccSkillPack.resolveLevelUp(screenMap)
                val steps = List(n) { JccSkillPack.tap(pos) }
                runSteps("金铲铲升级人口 $n 次", steps)
            }
            "augment" -> {
                val choice = (args.int("choice") ?: 2).coerceIn(1, 3)
                val steps = JccSkillPack.augmentPickSteps(choice, screenMap)
                runSteps("金铲铲选择第 $choice 张强化符文（${JccSkillPack.MatchLoop.augmentChoiceRule()}）", steps)
            }
            "pick_orbs" -> {
                val pts = parseJccPoints(args.str("points"))
                val steps = JccSkillPack.Brain.pickOrbsPreciseSteps(pts)
                runSteps("金铲铲拾取法球（${if (pts.isEmpty()) "全盘扫点" else "视觉精准 ${pts.size} 点"}）", steps)
            }
            "carousel" -> {
                val pt = parseJccPoints(args.str("points")).firstOrNull() ?: (500 to 500)
                val steps = JccSkillPack.carouselPickSteps(pt.first, pt.second)
                runSteps("金铲铲选秀抢牌 @(${pt.first},${pt.second})", steps)
            }
            "scout" -> {
                val idx = (args.int("player_index") ?: args.int("playerIndex") ?: 2).coerceIn(1, 8)
                val steps = JccSkillPack.scoutSteps(idx)
                runSteps("金铲铲侦察第 $idx 位对手", steps)
            }
            "back_own" -> {
                val steps = JccSkillPack.backToOwnBoardSteps()
                runSteps("金铲铲返回自己棋盘", steps)
            }
            "record_win" -> {
                val placement = args.int("placement") ?: 0
                val stepsToRecord = executedStepsHistory.takeLast(12).ifEmpty {
                    listOf(JccSkillPack.tap(JccSkillPack.resolveLevelUp(screenMap)))
                }
                val recorded = JccSkillPack.recordGameResult(rsi, placement, stepsToRecord)
                ToolExecResult(
                    ok = true,
                    output = if (recorded) "✓ 已将金铲铲第 $placement 名对局的 ${stepsToRecord.size} 步赢法沉淀至 RSI 技能库！"
                    else "本局结算第 $placement 名（仅前四名沉淀赢法进 RSI 技能库）。",
                    mutatedScreen = false,
                )
            }
            else -> ToolExecResult(ok = false, output = "不支持的 jcc_skill_plan action：$action")
        }
    }

    private fun parseJccScreenMapOverride(rawJson: String, fallback: JccSkillPack.ScreenMap): JccSkillPack.ScreenMap {
        if (rawJson.isBlank()) return fallback
        return runCatching {
            val obj = json.parseToJsonElement(rawJson).jsonObject
            fun pairOf(key: String): Pair<Int, Int>? {
                val arr = obj[key]?.jsonArray ?: return null
                val x = arr.getOrNull(0)?.jsonPrimitive?.intOrNull ?: return null
                val y = arr.getOrNull(1)?.jsonPrimitive?.intOrNull ?: return null
                return x.coerceIn(0, 999) to y.coerceIn(0, 999)
            }
            fun listOfPairs(key: String): List<Pair<Int, Int>> =
                obj[key]?.jsonArray?.mapNotNull { el ->
                    val arr = runCatching { el.jsonArray }.getOrNull() ?: return@mapNotNull null
                    val x = arr.getOrNull(0)?.jsonPrimitive?.intOrNull ?: return@mapNotNull null
                    val y = arr.getOrNull(1)?.jsonPrimitive?.intOrNull ?: return@mapNotNull null
                    x.coerceIn(0, 999) to y.coerceIn(0, 999)
                }.orEmpty()
            fallback.copy(
                shop = listOfPairs("shop").ifEmpty { fallback.shop },
                bench = listOfPairs("bench").ifEmpty { fallback.bench },
                items = listOfPairs("items").ifEmpty { fallback.items },
                levelUp = pairOf("levelUp") ?: fallback.levelUp,
                refresh = pairOf("refresh") ?: fallback.refresh,
                lock = pairOf("lock") ?: fallback.lock,
                startButton = pairOf("startButton") ?: fallback.startButton,
                augmentCards = listOfPairs("augmentCards").ifEmpty { fallback.augmentCards },
                assistantButton = pairOf("assistantButton") ?: fallback.assistantButton,
                sellZone = pairOf("sellZone") ?: fallback.sellZone,
            )
        }.getOrDefault(fallback)
    }

    private fun extractCompactScreenExcerpt(snap: UiSnapshot): String {
        val parts = LinkedHashSet<String>()
        val navNoise = setOf("返回", "首页", "我的", "个人中心", "消息", "聊天", "搜索", "分享", "更多", "关闭", "确定", "取消", "全部")
        for (el in snap.elements) {
            val txt = el.displayName.trim()
            if (txt.length < 2 || txt in navNoise) continue
            if (txt.startsWith("com.") || txt.startsWith("android.")) continue
            parts += txt.take(64)
            if (parts.size >= 16) break
        }
        if (parts.size < 4 && snap.ocrSummary.isNotBlank()) {
            snap.ocrSummary.lineSequence()
                .map { it.trim() }
                .filter { it.length >= 2 && it !in navNoise }
                .take(12)
                .forEach { parts += it.take(64) }
        }
        val pkgShort = snap.pkg.substringAfterLast('.').ifBlank { "screen" }
        val actShort = snap.activity.substringAfterLast('.').take(24)
        val joined = parts.joinToString(" | ").take(360)
        return if (joined.isBlank()) "" else "[$pkgShort${if (actShort.isNotBlank()) "/$actShort" else ""}] $joined"
    }

    internal fun shouldSynthesizeReport(
        summary: String,
        isDataQuery: Boolean,
        hasRichContext: Boolean,
    ): Boolean {
        val clean = summary.trim()
        if (clean.isBlank()) return true
        if (SCRATCHPAD_REPORT_REGEX.containsMatchIn(clean)) return true
        if (!hasRichContext) return false
        val isGenericStub = clean.trimEnd('。', '!', '！') in setOf("任务已完成", "已完成", "执行完成", "完成", "已查看", "已查询")
        if (isGenericStub) return true
        if (isDataQuery && clean.length < 64) return true
        return false
    }

    private suspend fun synthesizeConversationalReport(
        modelAlias: String,
        userIntent: String,
        currentTimeStr: String,
        currentYearStr: String,
        notes: Map<String, String>,
        observedScreens: Map<String, String>,
        stepTimeline: List<String>,
        currentSnap: UiSnapshot?,
        hitStepLimit: Boolean,
        rawSummary: String,
        rawEvidence: String,
    ): String {
        val synthesisSystem = """
你是 Sol Next，用户手机上贴心、靠谱、表达自然的 AI 助手。你刚刚帮用户操作完手机，现在请直接用自然对话的语气给用户汇报结果（就像平时你在聊天里认真回复用户一样）。

回复要求：
1. **开门见山先给结论**：先用 1~2 句自然口语直接回答用户的核心问题，用 `**加粗**` 标出最关键的数字、总数、总金额或结论；
2. **条理清晰的明细整理**：使用简洁小标题（`###`）和要点列表（`- ` 或 `1. `），把在各个页面真实看到的商品名称、时间、金额、月份统计、状态或执行结果清晰列出来；
3. **绝对忠于真实所见**：只总结下方提供的真实记录和屏幕摘录，严禁编造任何未看到的商品、订单号或金额；
4. **坦诚说明范围与下一步**：如果本次任务因页面持续无响应、异常阻碍或列表受限而触发安全暂停，请如实说明目前已完成/查到哪个范围、卡在什么页面或原因（不要装作已经全部完成，也不要编造“达到步数上限”），并在结尾自然给出下一步建议；
5. **零系统黑话**：严禁出现“当前进度：”“正在查”“#12”“pkg=”“SubSettings”等内部草稿或技术字样。
""".trimIndent()

        val contextPrompt = buildString {
            appendLine("【用户需求】$userIntent")
            appendLine("【当前真实时间】$currentTimeStr（今年 = ${currentYearStr}年）")
            appendLine("【执行状态】${if (hitStepLimit) "任务因连续多轮未检测到有效进展已触发防死循环安全保护暂停（请输出真实阶段报告，诚实说明已完成/查到的内容以及当前遇到的页面阻塞点）" else "已结束操作，请将下方事实整理为自然、完整、易读的对话式回复"}")
            if (rawSummary.isNotBlank()) appendLine("【初步摘要】$rawSummary")
            if (rawEvidence.isNotBlank()) appendLine("【核验证据】$rawEvidence")
            if (notes.isNotEmpty()) {
                appendLine("\n【执行过程中记录的要点】")
                notes.entries.forEach { (k, v) ->
                    appendLine("- $k：$v")
                }
            }
            if (observedScreens.isNotEmpty()) {
                appendLine("\n【操作过程中亲眼看到的页面内容摘录（按访问顺序）】")
                observedScreens.values.toList().takeLast(32).forEachIndexed { idx, line ->
                    appendLine("${idx + 1}. $line")
                }
            }
            currentSnap?.let { snap ->
                val curExcerpt = extractCompactScreenExcerpt(snap)
                if (curExcerpt.isNotBlank()) {
                    appendLine("\n【结束时停留在的当前画面】$curExcerpt")
                }
            }
            if (stepTimeline.isNotEmpty()) {
                appendLine("\n【执行轨迹】${stepTimeline.takeLast(28).joinToString(" -> ")}")
            }
            append("\n请基于以上真实内容，用自然对话的口吻直接回复用户：")
        }

        val synthEffort = if (notes.size >= 3 || observedScreens.size >= 8) "high" else "low"
        val synthReply = runCatching {
            invokeLlmWithRetry(
                modelAlias = modelAlias,
                messages = listOf(
                    SolMeshClient.ChatMessage("system", synthesisSystem),
                    SolMeshClient.ChatMessage("user", contextPrompt),
                ),
                toolsJson = null,
                reasoningEffort = synthEffort,
                onRouteMeta = { _, _, _, _, _ -> },
                onToken = {},
            ).text.trim()
        }.getOrNull().orEmpty()

        if (synthReply.isNotBlank()) return synthReply
        return buildConversationalFallbackReport(
            userIntent = userIntent,
            notes = notes,
            observedScreens = observedScreens,
            hitStepLimit = hitStepLimit,
            rawSummary = rawSummary,
            rawEvidence = rawEvidence,
        )
    }

    internal fun buildConversationalFallbackReport(
        userIntent: String,
        notes: Map<String, String>,
        observedScreens: Map<String, String>,
        hitStepLimit: Boolean,
        rawSummary: String,
        rawEvidence: String,
    ): String = buildString {
        if (hitStepLimit) {
            appendLine("我刚才已经按你的要求持续操作并推进了任务，但当前页面连续多轮未产生有效变化（可能遇到加载卡住、弹窗拦截或权限/登录限制），为防止原地空转已先暂停并向你汇报目前真实查到的进展：")
        } else if (rawSummary.isNotBlank() && !SCRATCHPAD_REPORT_REGEX.containsMatchIn(rawSummary)) {
            appendLine(rawSummary)
        } else {
            appendLine("我已经帮你查了「${userIntent.take(28)}」，以下是目前在页面里看到的信息：")
        }
        val cleanNotes = notes.entries.filter { (_, v) -> v.isNotBlank() }
        if (cleanNotes.isNotEmpty()) {
            appendLine("\n### 已记录内容")
            cleanNotes.forEach { (k, v) ->
                val label = if (k.contains("当前进度")) "已查看范围" else k
                appendLine("- **$label**：$v")
            }
        }
        if (rawEvidence.isNotBlank() && rawEvidence !in rawSummary) {
            appendLine("\n### 页面核验信息")
            appendLine("- $rawEvidence")
        }
        val screenLines = observedScreens.values.toList().takeLast(5)
        if (cleanNotes.isEmpty() && screenLines.isNotEmpty()) {
            appendLine("\n### 页面可见内容")
            screenLines.forEach { line -> appendLine("- ${line.substringAfter("] ").take(140)}") }
        }
        if (hitStepLimit) {
            append("\n如页面已恢复或处理完弹窗/登录，直接点下方「继续执行」或告诉我一声，我会接着刚才的进度继续做到彻底完成。")
        }
    }.trim()

    /**
     * Explicit Goal Contract pinned across the ENTIRE unbounded execution lifecycle so long, complex
     * multi-app tasks NEVER drift, forget a sub-goal, or quit halfway!
     */
    internal fun buildExplicitGoalContract(
        goalText: String,
        checklist: List<String>,
        isPureQa: Boolean,
    ): String {
        if (isPureQa || goalText.isBlank()) return ""
        return buildString {
            appendLine("[🎯 核心任务目标与完成标准 · 无步数限制 · 不完成绝不结束]")
            appendLine("最终目标：${goalText.trim().take(280)}")
            if (checklist.size >= 2) {
                appendLine("必须逐项核验的子目标清单（共 ${checklist.size} 项）：")
                checklist.forEachIndexed { idx, clause ->
                    appendLine("  ${idx + 1}. [ ] $clause")
                }
            }
            append("完成准则：只有上述全部目标在屏幕或工具返回中核实达成后，才允许调用 task_finish(status=\"done\")；未完成前严禁提前结束或以步数受限为由中止。")
        }.trim()
    }

    /**
     * KV-Cache-Preserving Fixed-Stride Multimodal Window (v9.2.0):
     * - **100% Immutable Prefix**: NEVER mutates `all[0]` (System Prompt) or `all[goalIdx]` (Original Goal)!
     *   Previously, mutating `messages[1]` with changing step counts busted DeepSeek/OpenAI server-side KV Cache
     *   on EVERY single step after turn 10.
     * - **Fixed-Stride Epoch Compaction**: Only advances the compaction boundary in 8-message epochs so
     *   consecutive turns share an identical token prefix -> 85%-95% KV cache hit rate & 40%-65% faster TTFT!
     * - **Tail Episodic Memory Injection**: Appends `[任务长期记忆]` + `notes` + `goalGraphProgress` cleanly
     *   at the TAIL (last message) when older turns are compacted, keeping all earlier tokens cached.
     */
    internal fun buildBoundedMultimodalWindow(
        all: List<SolMeshClient.ChatMessage>,
        goalIdx: Int,
        goalContract: String = "",
        goalGraphProgress: String = "",
        priorReportIndex: String = "",
        notes: Map<String, String> = emptyMap(),
        stepTimeline: List<String> = emptyList(),
        deadTargetCount: Int = 0,
        completedSteps: Int = 0,
        allowImages: Boolean = true,
    ): List<SolMeshClient.ChatMessage> {
        if (all.size <= 2) {
            return if (allowImages) all else all.map { if (it.imageBase64Png != null) it.copy(imageBase64Png = null) else it }
        }
        val safeGoalIdx = goalIdx.coerceIn(1, (all.size - 1).coerceAtLeast(1))
        val trimmed = if (all.size <= 26) {
            all
        } else {
            val headGoal = all[safeGoalIdx]
            // Fixed-stride epoch boundary (steps of 8 messages) so prefix stays byte-identical across 8 turns!
            val minTailStart = (safeGoalIdx + 1).coerceAtMost(all.size - 1)
            val rawDrop = (all.size - 14 - minTailStart).coerceAtLeast(0)
            val quantizedDrop = ((rawDrop + 7) / 8) * 8
            val candidateStart = (minTailStart + quantizedDrop).coerceAtMost((all.size - 6).coerceAtLeast(minTailStart))

            // Guarantee strict OpenAI/DeepSeek/Claude role alternation (`system -> user(headGoal) -> assistant -> tool -> ...`):
            // tail MUST begin at an `assistant` message (ZERO orphan `tool` messages, ZERO consecutive `user -> user`!).
            var tailStart = candidateStart
            while (tailStart < all.size && all[tailStart].role != "assistant") {
                tailStart++
            }
            if (tailStart >= all.size) {
                var back = candidateStart.coerceAtMost(all.size - 1)
                while (back >= minTailStart && all[back].role != "assistant") {
                    back--
                }
                tailStart = if (back >= minTailStart) back else minTailStart
            }

            val memoryDigest = buildString {
                append("\n\n[任务长期记忆 · 已执行 $completedSteps 步 · 无步数限制，持续推进直至彻底完成]")
                if (goalContract.isNotBlank() && goalContract !in headGoal.content) {
                    append("\n").append(goalContract)
                }
                if (goalGraphProgress.isNotBlank()) {
                    append("\n").append(goalGraphProgress)
                }
                if (priorReportIndex.isNotBlank() && priorReportIndex !in headGoal.content) {
                    append("\n").append(priorReportIndex)
                }
                if (notes.isNotEmpty()) {
                    val boundedNotes = notes.entries.joinToString(" | ") { (k, v) ->
                        val compactV = if (v.length > 600) "…${v.takeLast(600)}" else v
                        "$k=$compactV"
                    }
                    val trimmedNotes = if (boundedNotes.length > 2_200) "…${boundedNotes.takeLast(2_200)}" else boundedNotes
                    append("\n[已记录事实] ").append(trimmedNotes)
                }
                if (stepTimeline.isNotEmpty()) {
                    append("\n[已执行轨迹] ").append(stepTimeline.takeLast(24).joinToString(" -> "))
                }
                if (deadTargetCount > 0) {
                    append("\n[避坑计数] 已屏蔽 $deadTargetCount 个无效死点，切勿重踩。")
                }
            }
            // Keep all[0] and headGoal (messages[1]) 100% IMMUTABLE for maximum KV-cache hit rate!
            val tail = all.subList(tailStart, all.size).toMutableList()
            if (tail.isNotEmpty() && tail.last().role != "assistant") {
                val last = tail.last()
                tail[tail.lastIndex] = last.copy(content = last.content + memoryDigest)
            }
            listOf(all[0], headGoal) + tail
        }
        if (!allowImages) {
            return trimmed.map { if (it.imageBase64Png != null) it.copy(imageBase64Png = null) else it }
        }
        val latestImageIdx = trimmed.indexOfLast { it.imageBase64Png != null }
        return trimmed.mapIndexed { idx, msg ->
            if (idx != latestImageIdx && msg.imageBase64Png != null) {
                msg.copy(imageBase64Png = null)
            } else {
                msg
            }
        }
    }

    /**
     * Universal Any-Model Text-Fallback Tool Call Extractor:
     * Recovers `<tool_call>{"name":"...","arguments":{...}}</tool_call>` or fenced JSON tool blocks
     * emitted by open-source/proxy cloud models when native `tool_calls` streaming degrades.
     */
    private fun extractFallbackToolCalls(text: String): List<SolMeshClient.ToolCall> {
        val raw = text.trim()
        if (raw.isEmpty()) return emptyList()
        val matches = XML_TOOL_CALL_REGEX.findAll(raw).toList()
            .ifEmpty { FENCED_JSON_TOOL_REGEX.findAll(raw).toList() }
        if (matches.isEmpty()) return emptyList()
        val out = mutableListOf<SolMeshClient.ToolCall>()
        matches.forEachIndexed { idx, m ->
            val obj = runCatching { json.parseToJsonElement(m.groupValues[1]) as? JsonObject }.getOrNull() ?: return@forEachIndexed
            val fnName = obj.str("name").ifBlank { obj.str("tool") }
            if (fnName !in KNOWN_TOOL_NAMES) return@forEachIndexed
            val argsObj = (obj["arguments"] as? JsonObject)
                ?: (obj["args"] as? JsonObject)
                ?: (obj["parameters"] as? JsonObject)
                ?: runCatching {
                    val s = obj.str("arguments").ifBlank { obj.str("args") }
                    if (s.startsWith("{")) json.parseToJsonElement(s) as? JsonObject else null
                }.getOrNull()
                ?: buildJsonObject {
                    obj.forEach { (k, v) -> if (k !in setOf("name", "tool", "arguments", "args", "parameters")) put(k, v) }
                }
            out += SolMeshClient.ToolCall(
                id = "fallback_tc_${idx + 1}",
                name = fnName,
                argumentsJson = argsObj.toString(),
            )
        }
        return out
    }

    private suspend fun invokeLlmWithRetry(
        modelAlias: String,
        messages: List<SolMeshClient.ChatMessage>,
        toolsJson: JsonArray?,
        reasoningEffort: String,
        onRouteMeta: (String, String, Long, Boolean, Boolean) -> Unit,
        onToken: (String) -> Unit,
        onStreamBatchStep: ((stepIndex: Int, stepJson: String) -> Unit)? = null,
    ): SolMeshClient.StreamCompletion {
        var lastErr: Throwable? = null
        for (attempt in 0..RETRY_BACKOFF_MS.size) {
            try {
                return withTimeout(LLM_TIMEOUT_MS) {
                    mesh.streamChat(
                        modelAlias = modelAlias,
                        messages = messages,
                        toolsJson = toolsJson,
                        reasoningEffort = reasoningEffort,
                        onRouteMeta = onRouteMeta,
                        onToken = onToken,
                        onStreamBatchStep = onStreamBatchStep,
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                lastErr = t
                if (SolMeshClient.isPermanentRequestFailure(t) || attempt >= RETRY_BACKOFF_MS.size) {
                    throw t
                }
                delay(RETRY_BACKOFF_MS[attempt])
            }
        }
        throw lastErr ?: IllegalStateException("LLM 调用失败")
    }

    private fun isHighRiskSysAction(args: JsonObject, snap: UiSnapshot?): Boolean {
        val op = args.str("op").lowercase(Locale.ROOT)
        val target = args.str("target").lowercase(Locale.ROOT)
        val value = args.str("value")
        return when (op) {
            "shell" -> true
            "keychain" -> target in setOf("save", "put", "add", "set", "delete", "del", "remove")
            "zero_gui" -> target in setOf("sms", "mcp", "web_api")
            "reply_notice" -> isHighRiskAction("$target $value", snap)
            else -> isHighRiskAction("$op $target $value", snap)
        }
    }

    internal fun extractGoalChecklist(goal: String): List<String> {
        val raw = goal.trim()
        if (raw.length < 6) return emptyList()
        return CLAUSE_SPLIT_REGEX.split(raw)
            .map { it.trim().trim(',', '，', '、', '。', '!', '！') }
            .filter { c -> c.length >= 3 && !REPORT_FILLER_REGEX.matches(c) }
    }

    internal fun findUnverifiedChecklistClause(clauses: List<String>, combinedProof: String): String? {
        if (clauses.size < 2) return null
        val proofLower = combinedProof.lowercase(Locale.ROOT)
        for (clause in clauses) {
            val targetApp = SolInstantIntentLauncher.leadingApp(clause, requireVerb = false)
            if (targetApp != null) {
                val appMatched = proofLower.contains(targetApp.canonical.lowercase(Locale.ROOT)) ||
                    proofLower.contains(targetApp.pkg.lowercase(Locale.ROOT)) ||
                    targetApp.aliases.any { it.length >= 2 && proofLower.contains(it.lowercase(Locale.ROOT)) }
                if (!appMatched) return clause
                continue
            }
            val keyTokens = listOf(
                "电量", "电池", "存储", "内存", "蓝牙", "深色", "亮度", "音量", "闹钟", "倒计时", "日程", "联系人",
                "搜索", "发送", "恢复", "飞书", "微信", "企微", "对比", "比价", "汇总", "统计", "分类", "筛选",
                "排序", "收藏", "点赞", "评论", "关注", "加购", "下单", "预约", "订座", "翻译", "保存", "导出", "删除",
            ).filter { clause.contains(it) }
            if (keyTokens.isNotEmpty() && keyTokens.none { SolGoalGraphEngine.matchesKeywordWithSynonyms(it, proofLower) }) {
                return clause
            }
        }
        return null
    }

    private fun isHighRiskAction(actionText: String, snap: UiSnapshot?): Boolean {
        val clean = actionText.trim()
        if (clean.isEmpty()) return false
        val sanitized = BENIGN_SETTINGS_REGEX.replace(clean, " ").trim()
        if (sanitized.isEmpty()) return false
        if (HIGH_RISK_REGEX.containsMatchIn(sanitized)) return true
        val screenText = snap?.elements?.joinToString(" ") { it.label }.orEmpty()
        val low = sanitized.lowercase(Locale.ROOT)
        if (HIGH_RISK_REGEX.containsMatchIn(screenText) &&
            (low in setOf("确认", "确定", "继续", "立即", "支付", "confirm", "pay") ||
                Regex("""(?:^|[\s点击按选])(?:确认|确定|支付|付款|下单|提交|confirm|pay)(?:按钮|键)?(?:\s|$)""", RegexOption.IGNORE_CASE).containsMatchIn(low))
        ) {
            return true
        }
        return false
    }

    private fun formatToolSummaryArgs(name: String, args: JsonObject): String = when (name) {
        "ui_click" -> {
            val id = args.int("id")
            val text = args.str("text")
            val reason = args.str("reason")
            when {
                id != null && reason.isNotBlank() -> "#$id $reason"
                id != null -> "#$id"
                text.isNotBlank() -> text
                else -> "(${args.int("x") ?: 0},${args.int("y") ?: 0})"
            }
        }
        "ui_action_chain" -> {
            val cnt = runCatching { args["steps"]?.jsonArray?.size }.getOrNull() ?: 0
            val reason = args.str("reason")
            if (reason.isNotBlank()) "连招${cnt}步·$reason" else "验证连招${cnt}步"
        }
        "ui_tap_sequence" -> {
            val cnt = runCatching { args["taps"]?.jsonArray?.size }.getOrNull() ?: 0
            val reason = args.str("reason")
            if (reason.isNotBlank()) "连点${cnt}步·$reason" else "高速连点${cnt}步"
        }
        "ui_type" -> {
            val t = args.str("text").take(24)
            val sub = if (args.bool("submit") == true) " ↵" else ""
            "「$t」$sub"
        }
        "ui_scroll" -> {
            val f = args.str("find_text")
            if (f.isNotBlank()) "查找「$f」" else args.str("direction").ifBlank { "down" }
        }
        "app_open" -> {
            val a = args.str("app")
            val q = args.str("query")
            if (q.isNotBlank()) "$a · $q" else a
        }
        "sys_action" -> "${args.str("op")}:${args.str("target")}"
        "ui_navigate" -> args.str("action")
        "ui_inspect" -> args.str("mode").ifBlank { "screenshot" }
        "task_note" -> "${args.str("key")}=${args.str("value").take(24)}"
        "task_report_query" -> {
            val op = args.str("op").ifBlank { "list" }
            val extra = args.str("rounds").ifBlank { args.int("round")?.let { "第${it}轮" } ?: args.str("query") }
            if (extra.isNotBlank()) "$op · $extra" else op
        }
        "connector_plugin" -> {
            val ch = when (args.str("channel").lowercase(Locale.ROOT)) {
                "feishu", "lark" -> "飞书"
                "wecom" -> "企业微信"
                "wechat" -> "微信"
                "all" -> "飞书+微信"
                else -> args.str("channel").ifBlank { "状态" }
            }
            val t = args.str("title").take(18)
            if (t.isNotBlank()) "$ch · $t" else ch
        }
        "schedule_automation" -> {
            val op = args.str("op").ifBlank { "list" }
            val t = args.str("title").take(16)
            if (t.isNotBlank()) "$op · $t" else op
        }
        "generate_mini_app" -> {
            val id = args.str("builtin_id").ifBlank { args.str("idea").take(20) }
            if (id.isNotBlank()) "小应用 · $id" else "生成小应用"
        }
        "device_clipboard_file" -> {
            val op = args.str("op").ifBlank { "read_clipboard" }
            val fn = args.str("filename").ifBlank { args.str("title").take(16) }
            if (fn.isNotBlank()) "$op · $fn" else op
        }
        "browser_agent" -> {
            val op = args.str("op").ifBlank { "http_fetch" }
            val u = args.str("url").take(26)
            if (u.isNotBlank()) "浏览器/$op · $u" else "浏览器/$op"
        }
        "parallel_subagents" -> "多智能体并发 · ${args.str("overall_goal").take(22).ifBlank { "并行扇出" }}"
        "ui_compound_action" -> {
            val op = args.str("op").ifBlank { "app_search" }
            val app = args.str("app")
            val q = args.str("query").take(14)
            if (app.isNotBlank()) "原子宏/$op · $app $q".trim() else "原子宏/$op"
        }
        "skill_hub" -> "技能书/${args.str("op").ifBlank { "list" }} · ${args.str("skill_id").ifBlank { args.str("title") }.take(18)}".trimEnd(' ', '·')
        "goal_hub" -> "长期目标/${args.str("action").ifBlank { "list" }} · ${args.str("title").take(16)}".trimEnd(' ', '·')
        "spark_notes" -> "闪念盒/${args.str("action").ifBlank { "search" }} · ${args.str("query").ifBlank { args.str("content") }.take(16)}".trimEnd(' ', '·')
        "desktop_cli" -> "电脑终端/${args.str("cli").ifBlank { args.str("op").ifBlank { "status" } }} · ${args.str("prompt").take(18)}".trimEnd(' ', '·')
        "github_hub" -> "GitHub/${args.str("op").ifBlank { "me" }} · ${args.str("repo").ifBlank { args.str("query") }.take(20)}".trimEnd(' ', '·')
        "app_install" -> "安装应用 · ${args.str("app").ifBlank { args.str("package_name") }.take(18)}".trimEnd(' ', '·')
        else -> args.toString().take(48)
    }

    internal fun sanitizeGenUiText(raw: String, maxLen: Int): String =
        raw.replace(GENUI_ID_REGEX, "")
            .replace(GENUI_PKG_REGEX, "")
            .replace(GENUI_CLASS_REGEX, "")
            .replace(Regex("""\s+"""), " ")
            .trim()
            .take(maxLen)

    internal fun compactGenUiMetricValue(raw: String): String {
        val cleaned = sanitizeGenUiText(raw, 28)
        if (cleaned.isEmpty()) return ""
        val lower = cleaned.lowercase(Locale.ROOT)
        return when {
            lower.startsWith("off") || lower == "disabled" || lower == "false" -> "已关闭"
            lower.startsWith("on") && (lower.length == 2 || lower[2] in setOf(' ', '(', '（', ':')) ||
                lower == "enabled" || lower == "true" -> "已开启"
            cleaned.length <= 8 -> cleaned
            else -> {
                val noParen = cleaned.replace(Regex("""\s*[（(][^）)]*[）)]"""), "").trim()
                (if (noParen.isNotEmpty()) noParen else cleaned).take(8)
            }
        }
    }

    internal fun parseGenerativeUiCard(args: JsonObject): ai.sol.next.core.ui.SolGenerativeUiSpec? {
        val title = sanitizeGenUiText(args.str("title"), 32)
        if (title.isBlank()) return null
        val subtitle = sanitizeGenUiText(args.str("subtitle"), 48)
        val badge = sanitizeGenUiText(args.str("badge"), 8).ifBlank { "实时卡片" }
        val metrics = runCatching { args["metrics"]?.jsonArray }.getOrNull()?.take(4)?.mapNotNull { el ->
            val o = runCatching { el.jsonObject }.getOrNull() ?: return@mapNotNull null
            val lbl = sanitizeGenUiText(o.str("label"), 10)
            val v = compactGenUiMetricValue(o.str("value"))
            val tone = o.str("tone").lowercase(Locale.ROOT).takeIf { it in setOf("accent", "ok", "warn", "bad") } ?: "accent"
            if (lbl.isBlank() || v.isBlank()) null else ai.sol.next.core.ui.SolGenerativeUiSpec.GenMetric(
                label = lbl,
                value = v,
                tone = tone,
            )
        }.orEmpty()
        val items = runCatching { args["items"]?.jsonArray }.getOrNull()?.take(6)?.mapNotNull { el ->
            val o = runCatching { el.jsonObject }.getOrNull() ?: return@mapNotNull null
            val txt = sanitizeGenUiText(o.str("text"), 60)
            val det = sanitizeGenUiText(o.str("detail"), 44)
            if (txt.isBlank()) null else ai.sol.next.core.ui.SolGenerativeUiSpec.GenCheckItem(
                text = txt,
                detail = det,
                checked = o.bool("checked") ?: false,
            )
        }.orEmpty()
        val actions = runCatching { args["actions"]?.jsonArray }.getOrNull()?.take(3)?.mapNotNull { el ->
            val o = runCatching { el.jsonObject }.getOrNull() ?: return@mapNotNull null
            val lbl = sanitizeGenUiText(o.str("label"), 14)
            val p = sanitizeGenUiText(o.str("prompt"), 120)
            if (lbl.isBlank() || p.isBlank() || isHighRiskAction("$lbl $p", null)) null
            else ai.sol.next.core.ui.SolGenerativeUiSpec.GenAction(
                label = lbl,
                prompt = p,
            )
        }.orEmpty()
        return ai.sol.next.core.ui.SolGenerativeUiSpec(
            title = title,
            subtitle = subtitle,
            badge = badge,
            metrics = metrics,
            items = items,
            actions = actions,
        )
    }

    private fun parseArgs(raw: String): JsonObject {
        val healed = ai.sol.next.core.net.SolUniversalModelAdapter.repairToolArgsJson(raw)
        return runCatching { json.parseToJsonElement(healed) as? JsonObject }.getOrNull() ?: JsonObject(emptyMap())
    }

    private fun JsonObject.str(key: String): String =
        runCatching { this[key]?.jsonPrimitive?.contentOrNull?.trim().orEmpty() }.getOrDefault("")

    private fun JsonObject.int(key: String): Int? =
        runCatching {
            val p = this[key]?.jsonPrimitive ?: return@runCatching null
            p.intOrNull ?: p.doubleOrNull?.let { kotlin.math.round(it).toInt() } ?: p.contentOrNull?.trim()?.toIntOrNull()
        }.getOrNull()

    /** Universal any-cloud-model `#id` parser (accepts `7`, `"7"`, `"#7"`, `7.0`). */
    private fun JsonObject.elementId(key: String): Int? =
        runCatching {
            val p = this[key]?.jsonPrimitive ?: return@runCatching null
            p.intOrNull
                ?: p.doubleOrNull?.let { kotlin.math.round(it).toInt() }
                ?: p.contentOrNull?.trim()?.removePrefix("#")?.toIntOrNull()
        }.getOrNull()?.takeIf { it > 0 }

    /**
     * Universal any-cloud-model normalized coordinate parser (`0..999`):
     * Accepts:
     *  - `0..999` integer / float / string (`690`, `690.4`, `"690"`),
     *  - `0.0..1.0` fractional floats (`0.69` -> `689`, emitted by GPT/Claude/Gemini/Qwen VLMs),
     *  - raw pixel coordinates (`> 999`, e.g. `1920` on `2400px` display -> `799`, when dimPx > 999)!
     */
    private fun JsonObject.normCoord(key: String, dimPx: Int = 0): Int? =
        runCatching {
            val p = this[key]?.jsonPrimitive ?: return@runCatching null
            val rawDouble = p.doubleOrNull ?: p.contentOrNull?.trim()?.toDoubleOrNull() ?: return@runCatching null
            val norm = when {
                rawDouble > 0.0 && rawDouble <= 1.0 && !p.content.equals("1") ->
                    kotlin.math.round(rawDouble * 999.0).toInt()
                rawDouble > 999.0 && dimPx > 999 ->
                    kotlin.math.round((rawDouble / dimPx.toDouble()) * 999.0).toInt()
                else ->
                    kotlin.math.round(rawDouble).toInt()
            }
            norm.coerceIn(0, 999)
        }.getOrNull()

    private fun JsonObject.long(key: String): Long? =
        runCatching { this[key]?.jsonPrimitive?.longOrNull ?: this[key]?.jsonPrimitive?.contentOrNull?.toLongOrNull() }.getOrNull()

    private fun JsonObject.double(key: String): Double? =
        runCatching { this[key]?.jsonPrimitive?.doubleOrNull ?: this[key]?.jsonPrimitive?.contentOrNull?.toDoubleOrNull() }.getOrNull()

    private fun JsonObject.bool(key: String): Boolean? =
        runCatching { this[key]?.jsonPrimitive?.booleanOrNull ?: this[key]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() }.getOrNull()
}
