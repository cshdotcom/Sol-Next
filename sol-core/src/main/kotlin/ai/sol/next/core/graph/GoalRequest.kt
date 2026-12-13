package ai.sol.next.core.graph

/** Extracts a proposed outcome for review. No match grants consent or creates a schedule. */
object GoalRequest {
    data class Brief(
        val original: String,
        val desired: String,
        val constraints: List<String>,
        val recurring: Boolean,
        val external: Boolean,
        val clues: List<String>,
    )

    private fun pattern(s: String) = Regex(s, RegexOption.IGNORE_CASE)
    private val greeting = pattern("""^(?:你好[呀啊]?|您好|嗨|早上好|在吗|谢谢|多谢|再见|晚安|hello|hi|thanks|thank you|good morning|привет|спасибо|здравствуйте|bonjour|hola|hallo|こんにちは|안녕하세요)[。！!？?.,，\s]*$""")
    private val knowledge = pattern("""^(?:请问|请|你能|帮我)?(?:什么是|什么叫|如何|为什么|怎么理解|解释|介绍一下|科普|讲讲|告诉我什么|what (?:is|are|does)|why |how (?:do|can|to)|explain |что такое|почему |объясни|qu.est-ce|qué es|was ist)|(?:是什么意思|是什么|的原理|有什么区别)[。?？!！]*$""")
    private val quoted = pattern("""^(?:[“「『‘"«]|例句|教材|示例|原文|引用|example\b|quote\b|пример\b)|(?:这句话|作为例句|用作示例|as an example|это пример)""")
    private val reference = pattern("""这个|那个|这些|上次|刚才|之前|继续|上一[条个份]|下一[条个份]|照旧|也要|同样|换成|改成|\b(?:this|that|it|same|again|previous|continue|это|тоже|продолжи|предыдущ\p{L}*)\b""")
    private val limits = pattern(
        """(?:但(?:是)?|并且|而且)?(?:不要|不能|不许|不允许|不超过|不再|不发|不删|不得|不用|无需|切勿|别|禁止|只(?:要|在|限|用|看|保留|生成|读|允许|做)|仅|限于|必须|最多|至少|保留|除非|先让我|未经|需要我确认|预算|截止|在.{1,12}之前)|""" +
        """\b(?:do not|don['’]?t|never|without|only|except|must|keep|up to|no more than|at most|at least|before|under|no|avoid|not|только|без|сохрани|не|кроме|до|ничего не|не более|лишь|sans|seulement|sin|solo|ohne|nur)\b""",
    )
    private val recurring = pattern(
        """(?:每隔?\s*(?:\d+|[一二三四五六七八九十两]+)?\s*(?:个)?(?:工作日|周末|小时|分钟|星期|周|月|年|天|日|晚|早|次)|定期|按[周月日年]|周报|日报|月报|每天|隔天)|""" +
        """\b(?:daily|weekly|monthly|yearly|hourly|nightly|every|each (?:day|time|week|month)|on (?:mondays|tuesdays|wednesdays|thursdays|fridays|saturdays|sundays)|кажд\p{L}*|ежедн\p{L}*|еженед\p{L}*|ежемес\p{L}*|chaque|hebdomadaire|cada|semanal|täglich|wöchentlich|jeden|ogni|setiap)\b|毎[日週月]|매주|매일|كل يوم""",
    )
    private val times = pattern(
        """(?:每(?:个)?(?:工作日|星期|周)[一二三四五六日天末]?|每[天月日早晚]|(?:今|明|后)天|周[一二三四五六日天末]|(?:出差|旅行|开会|下班)(?:回来|结束|后)|(?:早上|上午|下午|晚上)?\s*\d{1,2}(?:[:：]\d{2}|点(?:半|\d{1,2}分)?)|(?:\d{4}[-/年])?\d{1,2}[-/月]\d{1,2}日?)|""" +
        """\b(?:(?:every|each|on)\s+(?:\d+\s+)?(?:day|week|month|morning|evening|night|monday|tuesday|wednesday|thursday|friday|saturday|sunday)s?|today|tomorrow|(?:at\s+)?\d{1,2}\s*(?:am|pm)|кажд\p{L}*\s+\p{L}+|завтра|сегодня)\b""",
    )
    private val external = pattern(
        """发送|发给|发到|转发|发布|提交|下单|预订|预约|付款|支付|转账|购买|上传|分享|回复|发邮件|删除|發送|""" +
        """\b(?:send|sent|email|publish|post|submit|purchase|buy|pay|transfer|share|forward|upload|book|reply|delete)\w*\b|отправ|опублик|оплат|заказ|перевести|удали|заброни|enviar|envoyer|senden|inviare""",
    )
    private val noAction = pattern("""(?:不要|不许|禁止|不允许|别|不能|无需|不发|不删|不用|\b(?:without|do not|don['’]?t|never|avoid|no|не|без|sans|sin|ohne)\b)""")

    fun parse(raw: String): Brief? {
        val input = raw.trim()
        if (input.isBlank() || input.codePointCount(0,input.length)>200 || input.startsWith("/") ||
            greeting.matches(input) || knowledge.containsMatchIn(input) || quoted.containsMatchIn(input)) return null
        val desired = input
        val clauses = desired.split(Regex("""[，,；;。\n]+""")).map { it.trim() }.filter { it.isNotEmpty() }
        val positive = clauses.map { clause -> noAction.find(clause)?.let { clause.take(it.range.first) } ?: clause }
        val constraints = clauses.mapNotNull { line -> limits.find(line)?.let { line.substring(it.range.first) } }
        val clues = (times.findAll(desired) + recurring.findAll(desired) + reference.findAll(desired)).sortedBy { it.range.first }
            .map { it.value.trim() }.distinct().toList().filterNot { s ->
                s.isEmpty() || times.findAll(desired).any { it.value.trim() != s && it.value.contains(s, true) }
            }
        return Brief(raw, desired, constraints, positive.any { recurring.containsMatchIn(it) },
            positive.any { external.containsMatchIn(it) }, clues)
    }
}
