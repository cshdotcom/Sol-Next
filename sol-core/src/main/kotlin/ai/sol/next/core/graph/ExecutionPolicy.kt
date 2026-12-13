package ai.sol.next.core.graph

/** Pure policy for safe recovery. A dispatch acknowledgement is not terminal evidence. */
object ExecutionPolicy {
    private val sideEffect = Regex(
        """转账|付款|支付|下单|购买|退款|删除|提交|发布|发给|发送|回复|发消息|私信|评论|加购|预约|报名|订票|确认订单|取消订单|扣款|兑换|领取|签到|拨打|\b(?:pay|buy|post|publish|send|reply|delete|remove|checkout|order|purchase|transfer|submit|book|confirm|redeem|claim|upload|call)\b""",
        RegexOption.IGNORE_CASE
    )
    private val externalTool = Regex("""(?:send|purchase|submit|pay|delete|write|publish|transfer|install|shell|place_order|book|upload|execute_code)""",RegexOption.IGNORE_CASE)
    private val transient = Regex(
        """超时|网络|断开|暂时不可用|连接失败|服务繁忙|请求过多|限流|读取失败|连接被重置|timeout|timed out|temporar|connection (?:reset|refused|closed|aborted)|network|disconnected|unreachable|broken pipe|stream (?:closed|reset)|unexpected end|socket|unknownhost|resolve host|overload|rate limit|(?:^|\D)(?:408|429|500|502|503|504)(?:$|\D)""",
        RegexOption.IGNORE_CASE
    )
    private val human = Regex(
        """人工|手动|已停止|已取消|拒绝|用户接管|验证码|权限|重新登录|待确认|未授权|密钥|余额不足|未配置|替代|cancelled|canceled|user stop|denied|captcha|permission|unauthorized|missing api|(?:^|\D)(?:400|401|402|403|404|422)(?:$|\D)""",
        RegexOption.IGNORE_CASE
    )
    private val historyRequest = Regex("""参考上次|参考之前|沿用上次|根据上次|接着上次|对比上次|对比之前|上次查|上回查|上次结果|use (?:the )?previous|compare (?:with |to )?last|last time|previous results?""", RegexOption.IGNORE_CASE)
    fun useHistory(goal:String) = historyRequest.containsMatchIn(goal)
    fun risky(goal:String) = sideEffect.containsMatchIn(goal)
    fun external(tool:String) = externalTool.containsMatchIn(tool)
    fun networkFailure(reason:String) = transient.containsMatchIn(reason) && !human.containsMatchIn(reason)
    fun retryDelay(reason:String, attempt:Int, uncertainWrite:Boolean):Long? {
        if (uncertainWrite || attempt !in 0..6 || !networkFailure(reason)) return null
        val limited = "429" in reason || reason.contains("rate limit",true) || "限流" in reason
        val first = if (limited) 4000L else 450L
        return (first shl attempt).coerceAtMost(if(limited) 30000L else 8000L)
    }
    fun shouldRetryScheduled(reason:String, goal:String, dispatched:Boolean) =
        !human.containsMatchIn(reason) && (!dispatched || (!risky(goal) && networkFailure(reason)))
    fun taskVerified(verified:Boolean, failure:String?, pendingSteer:Boolean, paused:Boolean) =
        verified && failure==null && !pendingSteer && !paused
}

/** Keep a write barrier after an ambiguous dispatch, even when the network recovers. */
class RetryBarrier(goal:String) {
    private var sensitiveGoal=ExecutionPolicy.risky(goal)
    private var actionStarted=false
    private var sideEffect=false
    fun steer(instruction:String) { sensitiveGoal=sensitiveGoal || ExecutionPolicy.risky(instruction) }
    fun start(tool:String) {
        if(tool !in listOf("ui_read","ui_inspect","ui_dump","read_screen","task_note","task_report_query","task_finish","app_open","os_open_app")) actionStarted=true
        sideEffect=sideEffect || ExecutionPolicy.external(tool)
    }
    val uncertainWrite get() = sideEffect || (sensitiveGoal && actionStarted)
}

/** Take a bounded, stable snapshot of progress, with the freshest record for each assignment. */
object ResumePlan {
    private val readOnly = Regex("""打开|启动|查询|查看|读取|读屏|检索|搜索|查找|询价|比价|对比|核对|\b(?:open|launch|read|find|compare|query|lookup|search|check|verify)\b""",RegexOption.IGNORE_CASE)
    private val change = Regex("""点击|点按|长按|修改|切换|输入|保存|清空|安装|移除|添加|点赞|关注|分享|授权|登录|确认|填写|签署|开启|关闭|\b(?:tap|click|press|toggle|write|update|input|edit|save|install|like|follow|share|switch|set|enable|disable)\b""", RegexOption.IGNORE_CASE)

    fun canResume(entry: TeamEntry) = entry.independent &&
        entry.state in setOf("interrupted", "error", "incomplete") &&
        entry.corrections.isEmpty() && readOnly.containsMatchIn(entry.goal) &&
        !ExecutionPolicy.risky(entry.goal) && !change.containsMatchIn(entry.goal) &&
        !ExecutionPolicy.external(entry.progress)

    fun recover(records:List<TeamEntry>,scope:String,tasks:List<String>,now:Long):List<TeamEntry> {
        if (tasks.size !in 2..48 || tasks.distinct().size!=tasks.size) return emptyList()
        val matching=records.asSequence().filter { it.thread==scope && now-it.at in 0..SolTeamJournal.TTL }
            .groupBy { it.batch }.values.filter { rows ->
                rows.size==tasks.size && rows.map { it.goal }.toSet()==tasks.toSet()
            }.maxByOrNull { rows -> rows.maxOf { it.at } } ?: return emptyList()
        if(matching.any { it.state=="running" })return emptyList()
        return tasks.mapNotNull { goal -> matching.single { it.goal==goal }.takeIf(::canResume) }
    }
}
