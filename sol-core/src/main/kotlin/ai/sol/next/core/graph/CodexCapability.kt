package ai.sol.next.core.graph

/** Exact product mentions take priority. Only suggest a capability. No installation side effects. */
object CodexCapability {
    private val aliases=mapOf("google-drive" to listOf("谷歌云端硬盘","Google Drive","гугл диск"),
        "google-calendar" to listOf("Google Calendar","谷歌日历","гугл календарь"),
        "gmail" to listOf("谷歌邮箱","Google Mail"),"outlook-email" to listOf("Outlook 邮件","Outlook mail"),
        "openai-developers" to listOf("OpenAI API","OpenAI 开发文档"),"github" to listOf("GitHub"),
        "build-web-apps" to listOf("制作网站","搭建网站","build a website","создай сайт"),
        "game-studio" to listOf("制作游戏","开发游戏","build a game","создай игру"),
        "canva" to listOf("可画","制作演示文稿","制作海报","make a presentation","создай презентацию"),
        "data-analytics" to listOf("分析数据集","分析电子表格","analyze a spreadsheet","анализ таблицы"))
    enum class Lane { CHAT, PHONE, CODE, EXTENSION, PLAN }
    private val question=Regex("""^(怎么|如何|什么是|为什么|请解释|how (can|do|to)|what is|why |как |что такое)""",RegexOption.IGNORE_CASE)
    private val device=Regex("""虚拟屏|手机上|手机里|用手机|[去在用](?:淘宝|京东|抖音|高德|去哪儿|微信|支付宝)|打开.{1,12}(应用|软件|APP)|on my phone|virtual screen|на телефоне|виртуальн.{1,4} экран""",RegexOption.IGNORE_CASE)
    private val coding=Regex("""(?:修复|排查|修改|修好|修|检查|重构|运行|执行|编写|实现|审查|写|调试|生成|改).{0,32}(?:测试|代码|脚本|程序|编译错误|编译报错|仓库|项目|组件|插件|单测|函数|bug|pull request)|\b(?:fix|review|write|refactor|debug|run|generate|implement)\b.{0,42}\b(?:code|script|repository|repo|tests?|function|build|pull request|bug|project)\b|(?:исправь|запусти|напиши|проверь).{0,30}(?:тест|код|скрипт|проект|функци)""",RegexOption.IGNORE_CASE)
    private val planning=Regex("""^((?:请|帮我|先|麻烦)?(?:把.{1,80}拆成步骤|分步骤规划|规划执行步骤|制定执行计划)|plan the steps|составь план)""",RegexOption.IGNORE_CASE)
    private val product=Regex("""(?:gmail|figma|slack|canva|google drive|github|jira|linear|notion|google calendar|谷歌邮箱|谷歌云端硬盘|谷歌日历|outlook mail|制作演示文稿|制作海报|создай презентацию|make a presentation)""",RegexOption.IGNORE_CASE)
    private val intent=Regex("""整理|查看|检查|查询|寻找|创建|制作|设计|同步|读取|发给|发送|分析|生成|帮我|\b(?:find|check|create|send|read|summarize|make)\b|проверь|создай|найди|покажи""",RegexOption.IGNORE_CASE)
    fun route(text:String):Lane {
        val q=text.trim()
        if(q.isEmpty() || q.length>12000 || question.containsMatchIn(q)) return Lane.CHAT
        if(device.containsMatchIn(q)) return Lane.PHONE
        if(planning.containsMatchIn(q)) return Lane.PLAN
        if(product.containsMatchIn(q) && intent.containsMatchIn(q)) return Lane.EXTENSION
        if(coding.containsMatchIn(q))return Lane.CODE
        return Lane.CHAT
    }
    fun suggest(text:String,available:Collection<String>):String? {
        val input=text.trim().lowercase()
        if(input.isBlank() || input.length>14000) return null
        return available.mapNotNull { id ->
            val direct=Regex("(?<![a-z0-9])"+Regex.escape(id.lowercase())+"(?![a-z0-9])").containsMatchIn(input)
            val score=if(direct) 1000+id.length else aliases[id]?.filter { input.contains(it,true) }?.maxOfOrNull {it.length} ?: 0
            if(score>0) id to score else null
        }.maxByOrNull {it.second}?.first
    }
    fun explicit(text:String):String? {
        val q=text.trim().replaceFirst(Regex("""^(?:/plugins?|/tools|用插件|使用插件|使用工具|用工具|插件帮我|use plugin|используй плагин)(?:[ :：]+|(?=[\u4e00-\u9fff]))""",RegexOption.IGNORE_CASE),"")
        return q.takeIf { it!=text.trim() && it.isNotBlank() }
    }
}
