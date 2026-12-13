package ai.sol.next.core.graph

/** Explicit read-only lookup shared by distinct applications, including a missing subject. */
data class SharedLookup(val apps:List<String>,val action:String,val subject:String) {
    fun tasks(value:String=subject):List<String> = apps.map { "打开$it$action${value.trim()}" }
    companion object {
        private val prefixes=listOf("请帮我","帮我","请","同时","分别","并行","一起","去","在","用","打开")
        private val actions=listOf("询价","查价","查询","搜索","检索","比价","查找","查看","调研","查","搜")
        private val summaries=listOf("汇总一下","汇总结果","整理结果","给我汇总","汇总")
        private val connectors=listOf("然后","最后","并且","再","并")
        private val prices=listOf("价格是多少","售价是多少","多少钱","价格","售价")
        // Splitting on literal separators and trimming each part avoids an unanchored whitespace
        // quantifier scanning every possible start position in a pasted, indented instruction.
        private val separators=Regex("""和|与|跟|及|、|，|,|\band\b""",RegexOption.IGNORE_CASE)
        private val extraAction=Regex("""然后|接着|之后|再去|再发|支付|下单|购买|订购|预订|私信|联系|客服|问卖家|发给|发送|回复|留言|加购|加入购物车|转账|拨打|删除|取消|提交|发布|修改|登录|复制|粘贴|[；;\n]""")
        private data class Parts(val apps:List<String>,val action:String,val subject:String)

        private fun stripPrefix(value:String):String {
            var at=0
            while(at<value.length) {
                val prefix=prefixes.firstOrNull {value.startsWith(it,at)} ?: break
                at+=prefix.length
                while(at<value.length && value[at].isWhitespace())at++
            }
            return value.substring(at)
        }
        private fun stripSummary(value:String):String {
            val plain=value.trimEnd('。','.','!','！','?','？')
            val summary=summaries.firstOrNull {plain.endsWith(it)} ?: return value
            var end=plain.length-summary.length
            while(end>0 && plain[end-1].isWhitespace())end--
            val connector=connectors.firstOrNull {end>=it.length && plain.regionMatches(end-it.length,it,0,it.length)}
            if(connector!=null)end-=connector.length
            while(end>0 && plain[end-1].isWhitespace())end--
            if(end>0 && plain[end-1] in "，,；;")end--
            return plain.substring(0,end)
        }
        private fun apps(names:String):List<String>? {
            val result=separators.split(names).map { part->
                var name=part.trim().removeSuffix("平台")
                if(name.endsWith("app",ignoreCase=true))name=name.dropLast(3).trimEnd()
                name
            }
            if(result.size<2 || result.any {it.length !in 2..24})return null
            val keys=result.map {SolMultiTaskSplitter.extractTargetAppKey(it) ?: return null}
            if(keys.distinct().size!=keys.size)return null
            return result
        }
        private fun before(value:String):Parts? {
            val prefix=listOf("查询","查看","查").firstOrNull(value::startsWith) ?: return null
            val price=prices.firstOrNull(value::endsWith) ?: return null
            if(value.length<=prefix.length+price.length)return null
            val body=value.substring(prefix.length,value.length-price.length).trim()
            // Check a literal app/subject boundary. App aliases may themselves contain 中/上.
            for(index in 1 until body.length) {
                if(body[index] !in "里上中")continue
                val names=apps(body.substring(0,index)) ?: continue
                return Parts(names,"询价",body.substring(index+1).trim())
            }
            return null
        }
        private fun after(value:String):Parts? {
            var position=-1
            var action=""
            for(candidate in actions) {
                val index=value.indexOf(candidate,startIndex=1)
                if(index>=0 && (position<0 || index<position)) {position=index;action=candidate}
            }
            if(position<0)return null
            var names=value.substring(0,position).trimEnd()
            listOf("同时","分别","一起").firstOrNull(names::endsWith)?.let {names=names.dropLast(it.length)}
            if(names.lastOrNull() in listOf('里','上','中'))names=names.dropLast(1)
            return Parts(apps(names) ?: return null,action,value.substring(position+action.length).trim())
        }
        fun parse(text:String):SharedLookup? {
            if(text.length !in 4..2048) return null
            val trimmed=text.trim()
            if(ExecutionPolicy.risky(trimmed)) return null
            val request=stripPrefix(stripSummary(trimmed)).trim().trimEnd('。','.','!','！','?','？')
            if(extraAction.containsMatchIn(request)) return null
            val parts=before(request) ?: after(request) ?: return null
            if(parts.subject.contains("然后") || parts.subject.contains("接着")) return null
            return SharedLookup(parts.apps,parts.action,parts.subject)
        }
    }
}
