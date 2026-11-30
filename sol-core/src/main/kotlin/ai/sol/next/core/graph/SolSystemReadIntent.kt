/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
 */

package ai.sol.next.core.graph

/** Parses requests that can be fully answered from local read-only system fields with zero false triggers. */
object SolSystemReadIntent {
    private val separator = Regex(
        """\s*(?:[，,、；;]|并且|同时|顺便|以及|和|与|并|\band\b)\s*""",
        RegexOption.IGNORE_CASE,
    )
    private val mutationGuard = Regex(
        """(?:打开(?!了吗|没|没有)|开启(?!了吗|没|没有)|启动|进入|关闭|关掉|设为|设置为|调到|调至|调整|调高|调大|加大|调低|调小|减小|切换|设置(?!权限)|连接(?!状态|了吗|情况)|断开|清理|清除|卸载|删除|锁屏|静音|振动|\b(?:turn\s+on|turn\s+off|enable|disable|set|open|launch|switch|toggle|connect|disconnect|clear|delete|uninstall|mute)\b)""",
        RegexOption.IGNORE_CASE,
    )
    private val request = Regex(
        """^(?:(?:请|帮我|给我|麻烦|现在|目前)\s*)*(?:(?:查看|检查|查询|查一下|查一查|看一下|看下|看看|读取|读一下|告诉我|说一下|获取|看一看|查|看)|(?:check|show(?:\s+me)?|tell\s+me|what(?:'s|\s+is)|how\s+much)\b)\s*""",
        RegexOption.IGNORE_CASE,
    )
    private val qualifier = Regex(
        """^(?:(?:当前|目前|现在|本机的?|我?手机的?|系统的|今天(?:的|是)?|今日(?:的|是)?|the\s+|my\s+|phone's\s+|device's\s+|current\s+|available\s+|remaining\s+)\s*)+""",
        RegexOption.IGNORE_CASE,
    )
    private val question = Regex(
        """(?:还剩多少电?|剩余多少电?|还有多少电?|是多少|是怎样的|怎么样|还有多少|多少|多大|百分之几|几号|星期几|周几|开了吗|打开了吗|开启了吗|连上了吗|连接了吗|是什么|吗|\bis\s+left\b|\bremaining\b|\btoday\b)$""",
        RegexOption.IGNORE_CASE,
    )
    private val implicitReadKeywords = Regex(
        """(?:还剩多少|还有多少|剩余多少|百分之几|星期几|周几|几月几号|几号|开了吗|打开了吗|开启了吗|连上了吗|\bwhat\s+day\b|\bwhat\s+date\b|\bis\s+left\b)""",
        RegexOption.IGNORE_CASE,
    )
    private val fields = listOf(
        "battery" to Regex("""电量|电池(?:状态|电量|情况|健康)?|电|battery(?:\s+(?:level|status|percentage))?"""),
        "network" to Regex("""网络(?:状态|连接|情况)?|wi-?fi(?:状态|名称|\s+status)?|wlan(?:状态)?|无线网(?:络|状态)?|连的(?:什么|哪个)(?:wi-?fi|网络)|network(?:\s+status)?"""),
        "storage" to Regex("""(?:剩余|可用|机身|手机)?(?:存储(?:空间|容量)?|空间|闪存)(?:大小|容量)?|storage(?:\s+space)?|free\s+space|disk\s+space"""),
        "memory" to Regex("""(?:剩余|可用)?(?:运行)?内存(?:大小|容量)?|运存(?:大小)?|memory|ram(?:\s+usage)?"""),
        "audio" to Regex("""(?:媒体|当前|系统)?音量(?:大小)?|声音(?:状态|模式|大小)?|响铃模式|volume(?:\s+level)?|audio(?:\s+status)?"""),
        "display" to Regex("""(?:屏幕|当前)?亮度|(?:screen\s+)?brightness"""),
        "bluetooth" to Regex("""蓝牙(?:状态|开关)?|bluetooth(?:\s+status)?"""),
        "device" to Regex("""设备信息|手机型号|本机型号|关于手机|关于本机|安卓版本|系统版本|device(?:\s+info|\s+model)?|android\s+version"""),
        "apps" to Regex("""(?:已安装|安装的|(?:手机里?)?装了)(?:多少个?)?(?:应用|软件|app)(?:数量|个数)?|installed\s+apps?\s+count"""),
        "admin" to Regex("""(?:设备|系统)?管理员权限|系统特权(?:状态)?|device\s+admin"""),
        "weekday" to Regex("""日期|几月几号|星期几|周几|今天星期几|今天周几|今天几号|day\s+of\s+(?:the\s+)?week|what\s+day(?:\s+(?:is\s+it|it\s+is))?(?:\s+today)?|date(?:\s+today)?"""),
    )

    fun parse(raw: String): List<String>? {
        val cleaned = raw.trim().trimEnd('。', '.', '！', '!', '？', '?')
        if (cleaned.length !in 2..120 || !SolInstantIntentLauncher.permitsLocalExecution(cleaned)) return null
        if (mutationGuard.containsMatchIn(cleaned)) return null
        val parts = cleaned.split(separator).filter { it.isNotBlank() }
        if (parts.size !in 1..8) return null
        val first = parts.first()
        if (!request.containsMatchIn(first) && !question.containsMatchIn(first) && !implicitReadKeywords.containsMatchIn(first)) {
            return null
        }
        return parts.map { part ->
            var token = part.trim()
            val tailQuestion = question.find(token)?.value.orEmpty()
            token = token.replace(request, "").replace(qualifier, "").trim()
            val stripped = token.replace(question, "").trim().replace(qualifier, "").trim().lowercase()
            val candidate = when {
                stripped.isNotEmpty() -> stripped
                tailQuestion.contains("电") -> "电量"
                tailQuestion.contains("星期几") || tailQuestion.contains("周几") || tailQuestion.contains("几号") -> "日期"
                else -> token.lowercase()
            }
            fields.firstOrNull { (_, pattern) -> pattern.matches(candidate) }?.first ?: return null
        }.distinct()
    }
}
