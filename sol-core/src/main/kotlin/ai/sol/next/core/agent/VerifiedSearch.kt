package ai.sol.next.core.agent

import ai.sol.next.core.graph.OsDriverPort
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** One search transaction. Retrying an observation never repeats the preceding side effect. */
object VerifiedSearch {
    data class Result(val frame:UiSnapshot?,val evidence:String?,val started:Boolean,val submitted:Boolean,val reason:String,
                      val dispatchUncertain:Boolean=false)
    private val search=Regex("""搜索|查找|检索|search|query|検索|검색|buscar|recherch|suchen|поиск""",RegexOption.IGNORE_CASE)
    private val entrance=Regex("""^(?:搜索|搜一搜|搜你|搜点|搜想|搜商品|搜宝贝|搜好物|找宝贝|search\b)""",RegexOption.IGNORE_CASE)
    private val unsafe=Regex("""密码|口令|验证码|手机号码|手机号|地址|账号|用户名|邮箱|聊天|消息|评论|回复|发送|登录|password|passwd|passcode|pwd|otp|account|username|address|email|message|chat|comment|reply|send|compose|пароль|сообщение|адрес""",RegexOption.IGNORE_CASE)
    private val submit=Regex("""搜索|查找|检索|search|поиск|найти|検索|검색|buscar|suchen""",RegexOption.IGNORE_CASE)
    private val noise=Regex("""搜索历史|历史搜索|搜索建议|热搜|猜你|相关搜索|推荐搜索|搜索框|搜索结果|搜索中|最近搜索|未找到|暂无|无结果|suggestion|search history|search results|no results|не найден""",RegexOption.IGNORE_CASE)
    private val emptyResults=Regex("""暂无(?:相关)?(?:商品|结果|内容)|没有找到(?:相关)?(?:商品|结果)|未找到(?:相关)?(?:商品|结果)|no results|nothing found|не найден""",RegexOption.IGNORE_CASE)
    private val resultId=Regex("""result|product|goods|auction|ware|sku|item[_-]?(?:title|name)""",RegexOption.IGNORE_CASE)

    private fun usable(e:UiElement)=e.enabled && e.bounds.isValid && !e.fromOcr && e.id>0 && !e.checkable
    private fun metadata(e:UiElement):String {
        val label=if(e.editable && e.value.isNotEmpty())"" else e.label
        return listOf(e.hint,e.resourceId.substringAfterLast('/'),e.className.substringAfterLast('.'),label).joinToString(" ")
    }
    private fun candidate(e:UiElement):Boolean {
        if(!usable(e))return false
        val meta=metadata(e)
        return (search.containsMatchIn(meta) || entrance.containsMatchIn(e.label.trim())) && !unsafe.containsMatchIn(meta)
    }
    fun field(frame:UiSnapshot):UiElement? = field(frame,false)
    private fun field(frame:UiSnapshot,enteredSearch:Boolean):UiElement? {
        if(frame.focusedInput?.isPassword==true)return null
        val editors=frame.elements.filter {it.editable && usable(it)}
        val explicit=editors.filter(::candidate)
        if(explicit.isNotEmpty())return explicit.singleOrNull()
        // A confirmed search entrance can lead to an obfuscated, unlabeled EditText. Its
        // editability and exclusive focus are observable even when resource IDs are not descriptive.
        val context=enteredSearch || search.containsMatchIn(frame.activity) || frame.elements.any {
            usable(it) && !it.editable && it.clickable && submit.matches(it.label.trim()) && it.bounds.centerY<400
        }
        return if(context)editors.singleOrNull()?.takeIf { !unsafe.containsMatchIn(metadata(it)) } else null
    }
    fun focused(frame:UiSnapshot,expected:String?=null):UiElement?=focused(frame,expected,false)
    private fun focused(frame:UiSnapshot,expected:String?,enteredSearch:Boolean):UiElement? {
        val e=field(frame,enteredSearch) ?: return null
        val focus=frame.focusedInput
        if(!e.focused || frame.elements.any {it.editable && it.focused && it.id!=e.id})return null
        if(focus?.elementId!=null && focus.elementId!=e.id)return null
        if(expected!=null) {
            val read=focus?.text ?: e.value
            if(read!=expected || (e.value.isNotEmpty() && e.value!=expected))return null
        }
        return e
    }
    private fun sameField(old:UiElement,next:UiElement):Boolean =
        old.resourceId==next.resourceId && (old.resourceId.isNotBlank() ||
            old.hint==next.hint && old.bounds.centerDistanceTo(next.bounds)<=48)

    private fun searchEntry(frame:UiSnapshot,learning:AppEntryMemory.Context?=null):UiElement? {
        val choices=frame.elements.filter {it.clickable && !it.editable && candidate(it) &&
            !noise.containsMatchIn(it.label) && it.bounds.centerY<420}
        if(choices.size<=1)return choices.singleOrNull()
        // A clickable search bar and its nested search icon expose the same destination.
        // Separate bars remain ambiguous. Choose the container only when it contains every alias.
        return choices.filter {outer->choices.all {inner->
            outer.bounds.left<=inner.bounds.left && outer.bounds.right>=inner.bounds.right &&
                outer.bounds.top<=inner.bounds.top && outer.bounds.bottom>=inner.bounds.bottom
        }}.maxByOrNull { it.bounds.area } ?: learning?.choose(frame,"search-entry",choices)
    }

    private fun evidence(old:UiSnapshot?,next:UiSnapshot,query:String):String? {
        val needle=LocalActionRanker.normalize(query)
        if(needle.isEmpty())return null
        val prior=old?.elements?.filterNot {it.editable}?.map {LocalActionRanker.normalize(it.label)}?.toSet().orEmpty()
        val queryAnchor=next.elements.filter {e-> usable(e) && e.bounds.centerY<420 &&
            (e.editable || candidate(e) || search.containsMatchIn(next.activity)) &&
            listOf(e.value,e.label).any {LocalActionRanker.normalize(it)==needle}}
            .minByOrNull {it.bounds.top}
        // Existing results (including a deep-link landing) need a visible exact query anchor.
        // A product recommendation containing the keyword on a home page is not search evidence.
        if(old==null && (queryAnchor==null || next.imeVisible))return null
        if(old==null) {
            val resultPage=search.containsMatchIn(next.activity) || next.elements.any {
                usable(it) && !it.editable && (it.label.trim() in setOf("搜索结果","Search results","Результаты поиска") ||
                    resultId.containsMatchIn(it.resourceId) && needle in LocalActionRanker.normalize(it.label) ||
                    emptyResults.containsMatchIn(it.label))
            } || next.elements.filter {usable(it) && it.label.trim() in setOf("综合","销量","价格","筛选","Sort","Filter")}
                .map {it.label.trim()}.distinct().size>=2
            if(!resultPage)return null
        }
        return next.elements.firstOrNull {e->
            val line=LocalActionRanker.normalize(e.label)
            val belowQuery=queryAnchor==null || e.bounds.top>=queryAnchor.bounds.bottom
            usable(e) && !e.editable && belowQuery && line!=needle &&
                needle in line && line !in prior && !noise.containsMatchIn(line+" "+e.resourceId) &&
                !unsafe.containsMatchIn(e.label) && !search.containsMatchIn(e.label.removePrefix(query)) &&
                (e.clickable || resultId.containsMatchIn(e.resourceId) || next.elements.any {
                    it.label.trim() in setOf("搜索结果","Search results","Результаты поиска")})
        }?.label ?: if(queryAnchor!=null && !next.imeVisible)next.elements.firstOrNull {
            usable(it) && !it.editable && it.bounds.top>=queryAnchor.bounds.bottom && emptyResults.containsMatchIn(it.label)
        }?.let {"搜索「$query」 · ${it.label}"} else null
    }

    /** Reads an already visible results page without repeating a search. */
    fun resultEvidence(frame:UiSnapshot,query:String):String?=evidence(null,frame,query)

    suspend fun run(initial:UiSnapshot,query:String,driver:OsDriverPort,gate:suspend()->Boolean,
                    directRequested:Boolean=false, screenAllowed:(UiSnapshot)->Boolean={true},
                    learning:AppEntryMemory.Context?=null,
                    enter:(suspend ()->Boolean)?=null):Result {
        var started=false
        var submitted=false
        var dispatchUncertain=directRequested
        var enteredSearch=false
        var learnedEntry:AppEntryMemory.Ticket?=null
        var lastObserved:UiSnapshot?=null
        fun stop(why:String):Result {learning?.failed(learnedEntry);return Result(null,null,started,submitted,why,dispatchUncertain)}
        suspend fun allowed():Boolean {
            currentCoroutineContext().ensureActive()
            return gate() && driver.currentForegroundPackage().equals(initial.pkg,true) && gate()
        }
        fun valid(s:UiSnapshot)=screenAllowed(s) && s.displayId==initial.displayId && s.pkg==initial.pkg && s.pkg.isNotBlank() &&
            !s.pkg.startsWith("ai.sol.next") && s.pkg!="com.android.systemui" && !SolSensitiveGuard.isFinancePackageOrName(s.pkg) &&
            !SolSensitiveGuard.isPaymentScreen(s.ocrSummary+"\n"+s.elements.joinToString("\n"){it.label}) &&
            s.focusedInput?.isPassword!=true
        suspend fun observe(attempts:Int,ready:(UiSnapshot)->Boolean):UiSnapshot? {
            repeat(attempts) { n->
                if(!allowed())return null
                if(n>0)driver.awaitForegroundChange((55L*n).coerceAtMost(200))
                if(!allowed())return null
                lastObserved=null
                val fresh=driver.captureControlPage() ?: return@repeat
                if(!valid(fresh) || !allowed())return null
                lastObserved=fresh
                if(ready(fresh))return fresh
            }
            return null
        }
        if(query.isBlank() || !valid(initial) || !allowed())return stop("页面或指令已变化。")
        resultEvidence(initial,query)?.let { return Result(initial,it,false,false,"") }
        val missing="当前尚未取得可编辑的搜索框，请继续核对搜索页面。"
        var typing=initial
        // A launched intent is only a request. Watch for the actual result before touching any
        // transient toolbar. Never resubmit the same query while its result is still loading.
        if(directRequested) {
            started=true
            var homeCount=0
            var previousBar:UiElement?=null
            var queryVisible=false
            val target=LocalActionRanker.normalize(query)
            typing=observe(18) { page ->
                if(resultEvidence(page,query)!=null) return@observe true
                val bar=field(page) ?: searchEntry(page,learning)
                val echoed=page.elements.any { e->e.bounds.centerY<420 &&
                    listOf(e.label,e.value).any { LocalActionRanker.normalize(it)==target } }
                queryVisible=queryVisible || echoed
                val inputReady=bar!=null && bar.editable && bar.focused && !echoed && page.imeVisible
                if(inputReady)return@observe true
                // Some clients consume VIEW but land on home. Only use the normal search path
                // after the same unfilled entry has persisted and the query never appeared.
                if(bar!=null && !echoed && !queryVisible && !search.containsMatchIn(page.activity) &&
                    page.elements.none { it.focused && it.editable }) {
                    homeCount=if(bar==previousBar)homeCount+1 else 1
                } else homeCount=0
                previousBar=bar
                homeCount>=6
            } ?: return stop("已请求直达搜索，正在等待可核验的结果，未重复提交。")
            resultEvidence(typing,query)?.let { return Result(typing,it,true,true,"") }
        }
        var searchField=field(typing)
        var editorActivity=typing.activity
        if(searchField==null && searchEntry(typing,learning)==null && typing.elements.none {it.editable}) {
            typing=observe(9){field(it)!=null || searchEntry(it,learning)!=null || resultEvidence(it,query)!=null}
                ?: return stop(missing)
            resultEvidence(typing,query)?.let {return Result(typing,it,false,false,"")}
            searchField=field(typing)
            editorActivity=typing.activity
        }
        // An existing result or accepted deep link above is not a new action on this page.
        val trial=learning?.experience?.begin(typing,LocalScreenAgent.Step(LocalScreenAgent.Verb.SEARCH))
        if(focused(typing)==null) {
            if(searchField==null && typing.elements.any {it.editable})return stop(missing)
            val target=searchField ?: searchEntry(typing,learning) ?: return stop(missing)
            if(!allowed())return stop("指令已变化。")
            started=true
            learnedEntry=learning?.ticket(typing,"search-entry",target)
            dispatchUncertain=true
            if(!driver.groundedClick(id=target.id).ok)return stop("搜索入口未核验，不重复点击。")
            enteredSearch=true
            typing=observe(12){focused(it,null,enteredSearch)!=null} ?: return stop(missing)
        }
        val editor=focused(typing,null,enteredSearch) ?: return stop(missing)
        if(searchField!=null && typing.activity==editorActivity && !sameField(searchField,editor))return stop(missing)
        if(!allowed())return stop("指令已变化。")
        started=true
        if(focused(typing,query,enteredSearch)==null) {
            dispatchUncertain=true
            val typed=driver.groundedType(id=editor.id,text=query,clear=true,submit=false)
            if(!typed.ok || typed.verifiedReadback.isNotEmpty() && typed.verifiedReadback!=query)
                return stop("输入内容未核验，未提交。")
        }
        val readback=observe(6) {s->s.activity==typing.activity && focused(s,query,enteredSearch)?.let {sameField(editor,it)}==true}
            ?: return stop("搜索框焦点或内容已变化，未提交。")
        if(!allowed())return stop("指令已变化，未提交。")
        val buttons=readback.elements.filter {it.clickable && !it.editable && candidate(it) &&
            submit.matches(it.label.trim()) && kotlin.math.abs(it.bounds.centerY-editor.bounds.centerY)<=100}
        if(buttons.size>1)return stop("多个搜索按钮，请核对。")
        val button=buttons.singleOrNull()
        if(button!=null || enter!=null) {
            if(!allowed())return stop("指令已变化，未提交。")
            dispatchUncertain=true
            submitted=if(button!=null)driver.groundedClick(id=button.id).ok else checkNotNull(enter).invoke()
            if(!submitted)return stop("提交结果未核验，不重复提交。")
        }
        val base=if(submitted)readback else initial
        lastObserved=null
        val result=observe(14){evidence(base,it,query)!=null}
        if(!allowed())return stop("任务已变更，结果待核对。")
        trial?.observe(result ?: lastObserved,result!=null)
        if(result==null)return stop("未看到新的匹配结果，不重复提交。")
        learning?.verified(learnedEntry)
        return Result(result,evidence(base,result,query),true,submitted,"")
    }
}
