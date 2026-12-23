// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

/** Scope a request already assigned by the CLI. Never schedules work or grants permissions. */
internal object MobileQqLevel {
    const val CLI_RULE = "Only for live QQ personal level requests, use the phone's qq-level-tasks skill. Keep QQ personal level tasks on one screen. Queries are read-only. Preserve the user's separate instructions for doing tasks and claiming rewards. Confirm payments or sharing separately. Verify each result."
    enum class Mode { READ_ONLY, EXECUTE }

    data class Intent(val perform: Boolean, val claim: Boolean) {
        val mode get() = if (perform || claim) Mode.EXECUTE else Mode.READ_ONLY
    }

    // Do not load task patterns on the ordinary dispatch path.
    private object Rules {
        val excludedMembership = Regex("""(?:不是|并非|非|不含|不包括|排除|不要看|不要查|不看|不查|别看|别查|忽略)(?:qq)?(?:超级)?会员(?:的)?等级(?=$|[，,。！!？?；;、）)])""")
        val other = Regex(
            """[a-z0-9]qq|qq[a-z0-9]|qq(?:的)?(?:音乐|邮箱|浏览器|空间|阅读|游戏|飞车|炫舞|钱包|会员|好友|群)|群(?:聊|成员)?等级|会员(?:的)?等级|好友等级|""" +
                """教程|攻略|如何|怎么|为什么|解释|能力|优化|开发|源码|代码|脚本|实现|提示词|写一|搜索|搜一下|输入|转述|回复|发给|告诉他|(?:发送|发)(?:一条)?消息说|""" +
                """技能|skill|程序|插件|工作流|机器人|自动化|等级(?:加速)?任务(?:助手|工具)|帮我写|模拟|教我|翻译|举例|示例|文案|在微信(?:里|中|上)|""" +
                """(?:发|转发|告诉|转告)(?:给)?(?:他|她|朋友|小[一-鿿])|假如|假设|如果|假装""",
        )
        val subject = Regex("""等级|几级|多少级|活跃天数|还差几天升级|距离升级|升级(?:加速|任务)""")
        val readOnly = Regex("""(?:仅|只)(?:仅|需|要|用)?(?:读|看|查|核对|浏览|打开|检查|确认|了解|告诉我)|只[做作]查询|(?:禁止|不要|别|勿|不许)(?:任何)?操作""")
        val query = Regex("""查|看看|核对|告诉我|有没有|哪些|几项|多少|是否|能否|规则|条件|资格|详情|情况|状态|进度|完成度|记录|多久|了没|吗|[?？]|(?:已经|^(?:我)?(?:今天)?qq).{0,48}(?:做完|完成|领完|领取)了""")
        // A question or a report can span several clauses. Splitting “做…并领奖吗”
        // first would turn the first half into an instruction.
        val question = Regex("""[?？]|吗|请问|想问|能不能|可不可以|能否|可否|是不是|是否|有没有|要不要|需不需要|了没|完没|行不行|可以不|[呢么]$|^(?:你|您)?(?:能|可以|会不会|方便)(?:帮|替|给|做|完成|领|把)""")
        val reported = Regex("""(?:已经|刚刚|刚才)(?!完成的|做完的|可领)|^(?:我)?(?:今天|今日|刚)?(?:已)?(?:做完了|做了|完成了|领了|领取了)|^(?:我)?(?:今天|今日)?qq[^，,。；;]{0,44}(?:已完成|都做了|做完了|领取了|领完了)(?=$|[，,。；;])""")
        val denied = Regex("""(?:不要|禁止|别|勿|不许|取消|无需|不用)(?:再|帮我|去|替我|给我|自动){0,3}(?:打开|进入|启动|操作|使用|去|在|把|将)qq""")
        val separator = Regex("""[，,。；;！!、\n]|然后|接着|顺便|并且?|之后|(?<!不)再|后(?=领|做|完成|执行)""")
        const val AVAILABLE = """(?:能|可)领(?:取)?的(?:(?:免费)?奖励)?(?:也|都)?"""
        const val START = """(?:^|请|帮我|给我|替我|麻烦你?|继续|自动|自主|一起|全部|任务全|奖励全|都给?|一键|去|顺手|今天|现在|直接|仅|只|qq[里中上]?|任务|奖励|能做的|$AVAILABLE)"""
        const val DO = """(?:做|完成|执行|处理|清掉|签到|打卡|加速)"""
        const val CLAIM = """(?:领取|领奖|领完|领了|领掉|领一下|领(?=qq|奖励|加速|任务|$))"""
        const val NO = """(?:不(?:要|用|再|许|能|准|得)?|禁止|别|勿|无需|跳过|取消)(?:自动|帮我|去|再|直接|一键|继续|实际|替我|给我){0,3}"""
        val perform = Regex(START + DO)
        val claim = Regex(START + CLAIM)
        val noPerform = Regex(NO + DO)
        // A negative can frame the whole reward phrase, not only the last verb.
        val noClaim = Regex(NO + """(?:把|将)?(?:$AVAILABLE|(?:免费)?奖励(?:都|也)?)?(?:领|点(?:击)?领取)""")
        val selfClaim = Regex("""(?:我自己|由我|留给我)(?:来|去|再|亲自)?领""")
        val selfPerform = Regex("""(?:我自己|由我|留给我)(?:来|去|再|亲自)?$DO""")
        const val ACTION = """(?:打开|启动|进入|进|用|在|做完?|完成|处理|查查|查询|查看|查|看看|领取?|领奖|加速|执行)"""
        const val PREFIX = """(?:请你?|帮我|替我|给我|麻烦你?|继续|今天的?|今日的?|把|将|去|仅|只|我的?|全部|直接|全?自动|全?自主|一键)"""
        const val DETAIL = """(?:今天的?|今日的?|我的|个人|免费|每日|日常|全套|所有|全部|一个|的)"""
        // Match an explicit leading app name or a direct personal-level instruction only.
        // A later occurrence in a different app's search term is never a launch request.
        // Keep the app target when users describe the reward after the task name.
        const val REWARD_TAIL = """(?:中|里)?的?(?:目前|现在|今日|今天)?(?:已完成的?|可领取?的?|能领取?的?|免费|签到|打卡|阅读|浏览|观看|在线){1,3}(?:奖励|加速|活跃天数)"""
        val appGoal = Regex(
            "^$PREFIX{0,5}$ACTION?(?:一下|下)?$DETAIL{0,3}" +
                """qq(?:里|中|上|后|的|[，,])?(?:帮我|然后|再|请|去|继续|把|将)?$ACTION?(?:一下|下)?$DETAIL{0,4}""" +
                """(?:等级(?:加速)?$DETAIL{0,3}(?:任务|奖励|页面|中心|进度)?|活跃天数|升级任务|多少级|几级)(?=$|[，,。！!？?；;、]|清单|列表|都|全|做|领|查|有|并|再|然后|后|还差|今天|进度|完成|奖励|加速|了|是多少|只做|已完成|的奖励|只领|帮我|自动|自主|$REWARD_TAIL)""",
        )
    }

    // Normalize only recognition text. Preserve the user's original wording in the CLI request.
    private const val TRADITIONAL = "幫開請簡級領獎勵執處務發進僅辦讀誤詢態驗後應蹤別畫鍵證嗎輸簽廣寫內續裡裏給規則況對費說區機聲們遊戲樂瀏覽個權電視導輕測無還幾碼優於項數躍啟復轉動線會員並語層麼當許腳隻傳條與連過為繼現順頁時圖幹學關腦難額業賬郵飛車錢達間離閱書讓體實將點擊確藍報從選擇樣習檢協錄專較際沒這結資試參詞詳頭"
    private const val SIMPLE = "帮开请简级领奖励执处务发进仅办读误询态验后应踪别画键证吗输签广写内续里里给规则况对费说区机声们游戏乐浏览个权电视导轻测无还几码优于项数跃启复转动线会员并语层么当许脚只传条与连过为继现顺页时图干学关脑难额业账邮飞车钱达间离阅书让体实将点击确蓝报从选择样习检协录专较际没这结资试参词详头"
    private fun normalized(goal: String): String? {
        if (!goal.contains("qq", true) && !goal.contains("ＱＱ", true) && !goal.contains("扣扣")) return null
        val compact = buildString(goal.length) {
            for (c in goal.lowercase().replace("扣扣", "qq").replace('ｑ', 'q')) {
                if (c.isWhitespace() && c != '\n') continue
                val i = TRADITIONAL.indexOf(c)
                append(if (i >= 0) SIMPLE[i] else c)
            }
        }
        if ("等级" !in compact && "几级" !in compact && "多少级" !in compact &&
            "活跃天数" !in compact && "升级" !in compact) return null
        return compact.replace(Rules.excludedMembership, "").trimStart('，', ',', '。', '、').takeIf { "qq" in it }
    }

    fun targetsApp(text: String): Boolean {
        val compact = normalized(text)?.trimEnd('。', '！', '!') ?: return false
        if (Rules.question.containsMatchIn(compact)) return false
        return Rules.appGoal.containsMatchIn(compact) && !Rules.other.containsMatchIn(compact) &&
            !Rules.denied.containsMatchIn(compact)
    }

    fun intent(goal: String): Intent? {
        val text = normalized(goal) ?: return null
        if (!Rules.subject.containsMatchIn(text) || Rules.other.containsMatchIn(text) || Rules.denied.containsMatchIn(text)) return null
        if (Rules.readOnly.containsMatchIn(text) || Rules.question.containsMatchIn(text) ||
            Rules.reported.containsMatchIn(text)) return Intent(false, false)
        var perform = false
        var claim = false
        for (clause in Rules.separator.splitToSequence(text)) {
            if (Rules.query.containsMatchIn(clause)) continue
            perform = perform || Rules.perform.containsMatchIn(clause)
            claim = claim || Rules.claim.containsMatchIn(clause)
        }
        return Intent(
            perform && !Rules.noPerform.containsMatchIn(text) && !Rules.selfPerform.containsMatchIn(text),
            claim && !Rules.noClaim.containsMatchIn(text) && !Rules.selfClaim.containsMatchIn(text),
        )
    }

    fun mode(goal: String): Mode? = intent(goal)?.mode

    fun briefing(goal: String): String? {
        val scope = intent(goal) ?: return null
        return buildString {
            appendLine("【QQ 个人等级】遵守原目标及后续限制。只在本屏当前 QQ 账号操作。先看当前页，按可见入口从头像或个人资料找到等级标识、等级加速或活跃天数。区分会员、群等级和广告。碰到登录、安全验证或保护页停下交回。")
            when {
                scope.mode == Mode.READ_ONLY -> appendLine("只读。仅导航和查看，禁止做任务、打卡、领取或开通。")
                scope.perform && scope.claim -> appendLine("仅按原文范围做免费任务并领取指定免费奖励。完成和领取须分别核验。")
                scope.perform -> appendLine("仅做原文指定范围的免费任务。未授权领奖，不点领取。")
                else -> appendLine("仅领取原文指定且已可领取的免费奖励，不做新任务。")
            }
            appendLine("由 CLI 使用 sol_vscreen_step，沿用 request_id 和最新 frame，每次一步。仅查看本人的等级信息，不打开私聊。按需读取今日清单，每行关联任务名、进度、按钮和条件。分行时先用 find 或 observe 核对归属，无法确定就停下。用 scroll 翻页并按任务去重，重见相同尾项即停。只在本次上下文核对前后状态，不记录账号或聊天内容。")
            if (scope.mode == Mode.EXECUTE) {
                appendLine("跳过已完成的动作。按同一行定位，页面变化后重新观察。返回清单复核该行前后状态及今日加速变化。去完成、已点击、倒计时和待到账都不能证明完成。结果不明先查记录，勿重复提交。")
                appendLine("付费、邀请、分享、发消息和对外授权须单独确认。")
            }
            append("仅报告本屏可核对的数值和逐项状态，区分已完成、可领取、已领取、待更新及受阻项。不得由计划或打开页面推断成功。")
        }
    }
}
