package ai.sol.next.core.graph

/** Installed applications are the only application vocabulary. Dependencies are zero-based. */
data class Assignment(val goal:String,val pkg:String,val dependsOn:List<Int> = emptyList())
data class AssignmentPlan(val tasks:List<Assignment>)
object UniversalAssignments {
    private val structure=Regex("""同时|分别|并行|然后|接着|以上结果|在.+(?:和|与|及|跟|、|，|,).+(?:里|中|内)|(?i:\band\b|\bthen\b|\bparallel\b)|(?m)^\s*1[.、)]""")
    private val connector=Regex("""[，,。;；\n]*\s*(同时|并行|然后|接着|(?i:and then|then|meanwhile|in parallel))\s*""")
    private val numbered=Regex("""(?m)^[ \t]*(\d+)[、)]\s*|^[ \t]*(\d+)\.[ \t]+""")
    private val globals=Regex("""(?:^|[。；;\n])\s*(?:全局条件|统一要求|所有任务要求|要求|条件|(?i:constraints|requirements))[:：]""")
    private val write=Regex("""发送|支付|下单|购买|删除|修改|写入|上传|发布|联系|私信|提交|保存|创建|添加|预约|安装|卸载|粘贴|(?i:\b(?:send|pay|buy|delete|modify|write|upload|publish|contact|submit|save|create|install|uninstall)\b)""")
    private val negative=Regex("""(?:禁止|不要|不得|不能|勿|不|(?i:do not |don't |never |without ))\s*$""")
    private val read=Regex("""只读|读取|查看|查验|检索|搜索|查询|分析|比较|对照|评估|识别|核对|检查|提取|汇总|总结|(?i:\bread.only\b|\bread\b|\binspect\b|\banaly[sz]e\b|\bcompare\b|\bquery\b|\bsearch\b|\bcheck\b|\bextract\b|\bsummari[sz]e\b)""")
    private val allPrevious=Regex("""以上|前面|之前|(?i:\babove\b|\bprevious\b|\btheir results\b)""")
    private val references=Regex("""第\s*(\d+)\s*(?:项|步)|(?i:(?:step|task)\s+(\d+))""")
    fun candidate(input:String):Boolean = input.length>=6 && structure.containsMatchIn(input)
    private fun hasWrite(text:String)=write.findAll(text).any { m -> !negative.containsMatchIn(text.substring(0,m.range.first).takeLast(20)) }
    fun plan(input:String,installed:Map<String,String>):AssignmentPlan? {
        if(!candidate(input) || installed.isEmpty() || hasWrite(input)) return null
        val aliases=installed.entries.filter { it.key.isNotBlank() && it.value.isNotBlank() }
        val grouped=aliases.groupBy { it.key.lowercase(java.util.Locale.ROOT) }
        if(grouped.values.any { rows->rows.map { it.value }.distinct().size>1 }) return null
        val lookup=grouped.mapValues { it.value.first().value }
        val pattern=Regex(lookup.keys.sortedByDescending { it.length }.joinToString("|") { name ->
            val a=if(name.first().isLetterOrDigit() && name.first().code<128) "(?<![A-Za-z0-9_.])" else ""
            val b=if(name.last().isLetterOrDigit() && name.last().code<128) "(?![A-Za-z0-9_.])" else ""
            a+Regex.escape(name)+b
        },RegexOption.IGNORE_CASE)
        val globalMatch=globals.find(input)
        val extra=globalMatch?.let { input.substring(it.range.first).trim() }.orEmpty()
        val main=globalMatch?.let { input.substring(0,it.range.first) } ?: input
        val numberedMatches=numbered.findAll(main).toList()
        val chunks=mutableListOf<Pair<String,Boolean>>()
        if(numberedMatches.isNotEmpty()) {
            if(numberedMatches.map { m->m.groupValues.drop(1).first { it.isNotEmpty() }.toIntOrNull() }!=numberedMatches.indices.map { it+1 }) return null
            val preface=main.substring(0,numberedMatches.first().range.first).trim()
            for((i,m) in numberedMatches.withIndex()) {
                val body=main.substring(m.range.last+1,numberedMatches.getOrNull(i+1)?.range?.first ?: main.length).trim()
                chunks+=(preface+"\n"+body).trim() to false
            }
        } else {
            var start=0;var sequential=false
            for(m in connector.findAll(main)) {
                val body=main.substring(start,m.range.first).trim()
                if(body.isNotBlank()) chunks+=body to sequential
                sequential=m.groupValues[1].lowercase() in listOf("然后","接着","then","and then")
                start=m.range.last+1
            }
            main.substring(start).trim().takeIf { it.isNotEmpty() }?.let { chunks+=it to sequential }
        }
        val tasks=mutableListOf<Assignment>()
        for((clause,sequential) in chunks) {
            val found=pattern.findAll(clause).toList()
            if(found.isEmpty() || !read.containsMatchIn(clause+extra)) return null
            val appMatches=found.distinctBy { lookup.getValue(it.value.lowercase(java.util.Locale.ROOT)) }
            if(found.size!=appMatches.size) return null
            val beforeApps=clause.substring(0,appMatches.first().range.first)
            val afterApps=clause.substring(appMatches.last().range.last+1)
            if(Regex("""(?:和|与|及|跟|、|,|，|(?i:\band))\s*$""").containsMatchIn(beforeApps) ||
                Regex("""^\s*(?:和|与|及|跟|、|,|，|(?i:and\b))""").containsMatchIn(afterApps)) return null
            val dependencies=mutableSetOf<Int>()
            if(sequential || allPrevious.containsMatchIn(clause)) dependencies+=tasks.indices
            for(m in references.findAll(clause)) {
                val n=m.groupValues.drop(1).first { it.isNotEmpty() }.toIntOrNull()?.minus(1) ?: return null
                if(n !in tasks.indices) return null
                dependencies+=n
            }
            if(appMatches.size>1) {
                if(numberedMatches.isNotEmpty() || sequential || dependencies.isNotEmpty()) return null
                for(pair in appMatches.zipWithNext()) {
                    val between=clause.substring(pair.first.range.last+1,pair.second.range.first)
                    if(!Regex("""\s*(?:和|与|及|跟|、|,|，|(?i:and))\s*""").matches(between)) return null
                }
                val prefix=clause.substring(0,appMatches.first().range.first)
                val tail=clause.substring(appMatches.last().range.last+1)
                if(tail.isBlank()) return null
                for(m in appMatches) tasks+=Assignment((prefix+m.value+tail+"\n"+extra).trim(),lookup.getValue(m.value.lowercase(java.util.Locale.ROOT)))
            } else {
                val pkg=lookup.getValue(appMatches.single().value.lowercase(java.util.Locale.ROOT))
                tasks.indexOfLast { it.pkg==pkg }.takeIf { it>=0 }?.let { dependencies+=it }
                tasks+=Assignment((clause+"\n"+extra).trim(),pkg,dependencies.sorted())
            }
        }
        if(tasks.size<2) return null
        return AssignmentPlan(tasks)
    }
}
