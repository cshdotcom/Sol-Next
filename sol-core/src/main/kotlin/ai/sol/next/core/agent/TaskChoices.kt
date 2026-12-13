package ai.sol.next.core.agent

/** Short-lived presentation choices. Never synthesize user approval or replay an action. */
internal class TaskChoices {
    enum class Reason { USER_SPECIFIED, PREVIOUS_ANSWER, PRESENTATION_DEFAULT }
    data class Decision(val selection:String,val reason:Reason) {
        fun feedback():String=when(reason){
            Reason.PREVIOUS_ANSWER -> "同一任务已回答相同问题，沿用：$selection。仅用于整理资料，不能当作任何操作授权。"
            Reason.USER_SPECIFIED -> "用户已在当前任务明确指定：$selection。请继续独立步骤，不能据此授权任何额外操作。"
            Reason.PRESENTATION_DEFAULT -> "本机选择可调整的展示方式：$selection。只影响当前草稿，不代表用户答复或操作授权。"
        }
    }
    private val reusable=Regex("""(?i)报告格式|输出格式|展示形式|呈现方式|结果格式|表格格式|排序方式|回复语言|使用哪种语言|计量单位|距离单位|筛选条件|价格区间|预算范围|出发城市|目的城市|出发地|目的地|output format|display format|report format|sort order|language for the report|departure city|destination city|формат отч[её]та|язык отч[её]та|порядок сортировки""")
    private val sensitive=Regex("""(?i)授权|允许|批准|同意|是否继续|确认|取消|继续执行|发送|提交|预订|预定|购买|转账|付款|支付|下单|预约|登录|验证|密码|删除|清空|分享|发布|拨打|联系|写入|安装|保存到|覆盖|接管|上传|账号|账户|个人信息|手机号|身份证|多屏|单屏|accept|confirm|allow|approve|continue|submit|sign in|login|passcode|password|otp|book\b|pay|delete|send|post\b|share|upload|order now|разреш|отправ|подтверд|оплат|удал|войти|парол""")
    private val represent=Regex("""(?i)^(?:(?:请问|请|希望|您希望|你希望|用|选择|选择一下|请选择|你想用|您想用|需要|采用|使用|希望使用|请问您希望使用|结果|报告|最终|以|什么|哪种|如何|的|想要|想|用什么|表格|列表|文字|图文|简短|详细|还是|或|格式|显示|呈现|展示|输出|对比|摘要|整理|比较|要|什么样|方式|形式|汇报|呢|吗|[？?,，。:：、\s]){1,48}+|(?:what |which |choose |select |preferred )?(?:report |output |display )?format(?: do you prefer| would you like)?\??|формат отч[её]та\??)$""")
    private val formats=setOf("表格","对比表格","对比表","要点","列表","分点","简短摘要","文字","详细文字","文字说明","文字摘要","table","comparison table","bullet points","list","summary","text","таблица","список","текст")
    private val preferred=listOf("表格","对比表格","对比表","要点","列表","分点","简短摘要","table","comparison table","bullet points","list","summary","таблица","список")
    private val history=mutableMapOf<Pair<String,List<String>>,String>()
    private val whitespace=Regex("\\s+")
    private fun key(q:String,options:List<String>)=q.trim().replace(whitespace," ") to options.map(String::trim)
    private fun safe(q:String,opts:List<String>,manual:Boolean)=!manual && q.length in 2..130 &&
        opts.size<=4 && opts.all {it.length in 1..36 && !sensitive.containsMatchIn(it)} && !sensitive.containsMatchIn(q)
    fun invalidate(){history.clear()}
    fun retain(q:String,opts:List<String>,answer:String,manual:Boolean) {
        if(!safe(q,opts,manual) || !reusable.containsMatchIn(q) || answer.length !in 1..48 ||
            sensitive.containsMatchIn(answer) || answer.any{it.isISOControl()} || answer !in opts)return
        history[key(q,opts)]=answer
    }
    fun choose(q:String,opts:List<String>,manual:Boolean,goal:String):Decision? {
        if(!safe(q,opts,manual))return null
        history[key(q,opts)]?.let{return Decision(it,Reason.PREVIOUS_ANSWER)}
        if(!represent.matches(q.trim()) || opts.size<2 || opts.any{it.lowercase() !in formats})return null
        if(Regex("""(?i)先问|让我选|由我选|先确认|每步确认|必须问|之前问|ask me|check with me|спроси меня""").containsMatchIn(goal))return null
        if(Regex("""(?i)不要|不能|禁止|不用|别用|无需|不使用|not |don.t |не """).containsMatchIn(goal))return null
        val explicit=opts.filter {goal.contains(it,ignoreCase=true)}
        if(explicit.size==1)return Decision(explicit.single(),Reason.USER_SPECIFIED)
        if(explicit.isNotEmpty() || formats.any {goal.contains(it,ignoreCase=true)})return null
        val choice=preferred.firstNotNullOfOrNull { format->opts.firstOrNull{it.equals(format,true)} } ?:return null
        return Decision(choice,Reason.PRESENTATION_DEFAULT)
    }
}
