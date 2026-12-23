package ai.sol.next.core.agent

import ai.sol.next.core.graph.ExecutionPolicy
import ai.sol.next.core.graph.OsDriverPort
import ai.sol.next.core.graph.SolScopedOsDriver
import ai.sol.next.core.graph.SolTaskRun
import ai.sol.next.core.privacy.SolPrivacyRedactor
import kotlinx.coroutines.*
import java.util.Locale

/** Compiles explicit user instructions only. Page content supplies observations, never executable clauses. */
object LocalScreenAgent {
    enum class Verb { OPEN, PRESS, FIND, READ, CHECK, SCROLL, BACK, SEARCH }
    data class Step(val verb:Verb,val target:String="")
    data class Plan(val goal:String,val steps:List<Step>) {
        /** Only an exact open-and-search can skip the app's landing page. */
        val directQuery:String? get()=steps.getOrNull(1)?.target?.takeIf {
            steps.size==2 && steps[0].verb==Verb.OPEN && steps[1].verb==Verb.SEARCH
        }
    }
    data class Outcome(
        val verified:Boolean, val reply:String, val completed:Int,
        val displayId:Int?=null,
        // Only an explicit pre-dispatch miss or an unmet read can pass to another executor.
        val canContinue:Boolean=false,
        val verifiedPrefix:String="",
        val packageName:String="",
    )
    /** Only user-authored clauses can become the next goal. Keep page text out of commands. */
    data class Continuation(val remaining:String,val completed:Int,val total:Int,val displayId:Int,
                            val packageName:String,val verifiedPrefix:String) {
        fun report(answer:String)=listOf(verifiedPrefix,answer).filter(String::isNotBlank).joinToString("\n")
        fun matches(frame:UiSnapshot?)=frame!=null && frame.displayId==displayId && frame.pkg==packageName
        fun instruction()="同一任务已核验前 $completed/$total 步。接着当前屏幕完成剩余要求，勿从头启动或重复已执行动作。"
    }

    fun continuation(steps:List<Step>,out:Outcome):Continuation? {
        if (out.verified || !out.canContinue || out.completed !in 0 until steps.size) return null
        val display=out.displayId ?: return null
        if (out.packageName.isBlank()) return null
        return Continuation(steps.drop(out.completed).joinToString("，",transform=::describe),
            out.completed,steps.size,display,out.packageName,out.verifiedPrefix)
    }

    /** Run only fully resolved requests. Each leg owns its app context but stays on one display.
     * A null return is legal only before the first launch. */
    suspend fun runSequence(parts:List<Plan>, resolve:(String)->String?, policy:SolSensitiveGuard.SensitivePolicy,
                            gate:suspend ()->Boolean, progress:(String)->Unit,
                            execute:suspend (Plan,String,Int?,(String)->Unit)->Outcome?):Outcome? {
        val total=parts.sumOf { it.steps.size }
        if(parts.size<2 || total>10)return null
        val packages=parts.map { part->
            val first=part.steps.firstOrNull()?.takeIf {it.verb==Verb.OPEN} ?: return null
            val pkg=resolve(first.target)?.takeIf {it.isNotBlank()} ?: return null
            if(SolSensitiveGuard.isFinancePackageOrName(pkg) || pkg.startsWith("ai.sol.next") ||
                pkg=="com.android.systemui" ||
                SolSensitiveGuard.evaluateAppEntry(first.target,policy=policy)?.requiresConfirmation==true)return null
            pkg
        }
        var display:Int?=null
        var completed=0
        val replies=mutableListOf<String>()
        fun stop(reason:String)=Outcome(false,(replies+reason).joinToString("\n"),completed,display)
        for((i,part) in parts.withIndex()) {
            if(!gate())return stop("任务已变化，后续应用未启动。")
            val app=part.steps.first().target
            val result=execute(part,packages[i],display) { label->
                val index=label.substringBefore('/').toIntOrNull() ?: 1
                progress("${completed+index}/$total · $app · "+label.substringAfter(" · "))
            } ?: return stop("未能核对「$app」，后续应用未启动。")
            if(!gate() || display!=null && result.displayId!=display)
                return stop("任务或屏幕已切换，已停止后续操作。")
            display=result.displayId
            completed+=result.completed
            val prefix=if(result.verified) "" else (replies+result.verifiedPrefix).joinToString("\n").trim()
            replies+="【$app】"+result.reply.take(1600)
            if(!result.verified || result.completed!=part.steps.size || display==null)
                return Outcome(false,replies.joinToString("\n"),completed,display,result.canContinue && !result.verified,prefix,result.packageName)
        }
        return Outcome(completed==total,replies.joinToString("\n"),completed,display)
    }

    private val prefix=Regex("""^(?:请帮我|你帮我|你给我|请给我|给我|帮我|麻烦你|请|please\s+|本地执行[：:]?|离线执行[：:]?)\s*""",RegexOption.IGNORE_CASE)
    private val boundary=Regex("""(?:[，,。；;\n]+|然后|接着|之后|再(?=打开|点击|点开|查看|滑|返回)|后(?=(?:确认显示|检查是否有|查看是否有|确认页面包含|读取|查看|查找|找到|搜索|搜一下|检索))|\s+(?:and then|then|and(?=\s+search\s+))\s+|\s*→\s*)""",RegexOption.IGNORE_CASE)
    private val open=Regex("""^(?:打开|进入|启动|open\s+|launch\s+)(.{1,72})$""",RegexOption.IGNORE_CASE)
    private val press=Regex("""^(?:点击|点按|点开|选择|tap\s+|click\s+)(.{1,64})$""",RegexOption.IGNORE_CASE)
    private val find=Regex("""^(?:找到|查找|定位|find\s+|locate\s+)(.{1,54})$""",RegexOption.IGNORE_CASE)
    private val check=Regex("""^(?:确认显示|检查是否有|查看是否有|确认页面包含|verify\s+|check for\s+)(.{1,64})$""",RegexOption.IGNORE_CASE)
    private val read=Regex("""^(?:读屏|识别当前屏幕|(?:读取|查看)(?:当前)?(?:页面|屏幕|界面)(?:文字|内容)?|提取(?:当前)?(?:页面|屏幕)文字|read (?:the )?(?:page|screen)|extract text)$""",RegexOption.IGNORE_CASE)
    private val search=Regex("""^(?:搜索|搜一下|搜|检索|search\s+(?:for\s+)?)(.{1,72})$""",RegexOption.IGNORE_CASE)
    // Check the full instruction before splitting off an app or a query. Otherwise
    // "打开淘宝不要搜索耳机" can look like a search in an app named "淘宝不要".
    private val qualifiedRequest=Regex(
        """[?？]|(?:吗|呢)[。.!！\s]*$|如果|假如|除非|否则|一旦|若是|仅当|能否|能不能|可不可以|不要|禁止|无需|不用|不必|不许|(?:别|勿|不)(?:再)?(?:搜|检索|点击|打开|启动|读取)|\b(?:if|unless|except|instead|never|don['’]t|do\s+not|only\s+when)\b""",
        RegexOption.IGNORE_CASE,
    )
    // An unsplit second action must never become part of a search term.
    private val searchFollowUp=Regex(
        """(?:并|顺便|同时|随后|再|接下来|后|就|然后)\s*(?:帮我|给我)?\s*(?:打开|进入|启动|点击|点开|读|查|看|找|搜|检索|选|返回|滚动|滑动|核对|告诉|汇总|截图|总结|分析|列出|提取|识别|比较|关注|收藏|点赞)|\b(?:and|then|also)\s+(?:open|launch|click|tap|read|view|find|locate|check|verify|search|extract|scroll|compare|report|summari[sz]e|tell|show)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val complexSearchTail=Regex("""找(?:个|一家|几家|一下)?(?:商家|店铺|店家|客服|老板)|询(?:询)?价|问(?:一下|问)?(?:价格|报价|价钱|客服|商家)|咨询|联系(?:商家|客服)|聊(?:一)?聊|比价|对比|筛选|排序|挑(?:一个|选)|选(?:一个|择)|看(?:评价|评论|详情)|加(?:入)?购|下单|预订|预定|规划|安排|帮我|并且|并(?=找|问|看|买|发|聊|查|对比|筛选)|(?:inquire|ask\s+(?:price|seller)|compare|contact\s+seller|order|book|plan\b)""",RegexOption.IGNORE_CASE)
    private val restricted=Regex("""密码|验证码|授权|付款|支付|登录|转账|购买|取消订单|发送|移除|清空|重置|卸载|允许|确认订单|订阅|充值|兑换|分享|领取|保存|[Pp]assword|pin code|one.time|passcode|sign in|permission|checkout|allow|subscribe|erase|reset|install|confirm|save|share""",RegexOption.IGNORE_CASE)
    private val splitApp=Regex("""^((?:(?:打开|进入|启动)[\p{L}\d._-]{2,26}?|(?:在|用|去)[\p{L}\d._-]{1,26}?))(?:里|中|上|内|并)?((?:搜索|搜一下|检索|点击|查找|读取|确认显示|检查是否有|查看是否有|确认页面包含|查看(?=(?:当前)?(?:页面|屏幕|界面)(?:文字|内容)?$)|找到).+)$""")
    private val ordinal=Regex("""^(?:第?[一二三四五六七八九十\d]+个|这[个里]|它|任意|随便|全部|first|any|it)$""",RegexOption.IGNORE_CASE)
    private val arrows=mapOf("下滑" to "down","向下滑动" to "down","往下滑" to "down","向下滚动" to "down",
        "向下滑" to "down","上滑" to "up","往上滑" to "up","向上滑动" to "up","向上滚动" to "up",
        "scroll down" to "down","scroll up" to "up","下一页" to "down","上一页" to "up")
    val screenOnly=Regex("""^(?:读屏|识别当前屏幕|提取当前屏幕文字|read screen)$""",RegexOption.IGNORE_CASE)
    fun parse(text:String):Plan? = compile(text, serial=false)

    /** Each part is a single-app plan. The caller must pin all parts to the same display. */
    fun sequence(text:String):List<Plan>? {
        if (text.length>512 || !secondOpen.containsMatchIn(text) ||
            conflictingMode.containsMatchIn(text)) return null
        val plan=compile(text,serial=true) ?: return null
        val starts=plan.steps.indices.filter { plan.steps[it].verb==Verb.OPEN }
        if(starts.size<2 || starts.first()!=0)return null
        val groups=(starts+plan.steps.size).zipWithNext { start,end ->
            val group=plan.steps.subList(start,end)
            // Scope each run to this explicit user clause. Never synthesize actions from a page.
            Plan(group.joinToString("，") { describe(it) },group)
        }
        return groups.takeIf { it.all { part->part.steps.size>1 } }
    }

    private val secondOpen=Regex("""(?:[，,。；;\n]|然后|接着|之后|再|then\s+|→)\s*(?:打开|进入|启动|open\s+|launch\s+)""",RegexOption.IGNORE_CASE)
    private val conflictingMode=Regex("""同时|多屏|并行|分别|如果|否则|不要|别再|无需|取消|不用|禁止|\b(?:parallel|unless|instead|if|except|not)\b""",RegexOption.IGNORE_CASE)

    fun describe(step:Step):String = when(step.verb) {
        Verb.OPEN -> "打开"+step.target
        Verb.PRESS -> "点击"+step.target
        Verb.CHECK -> "确认显示"+step.target
        Verb.FIND -> "找到"+step.target
        Verb.READ -> "读取页面"
        Verb.BACK -> "返回"
        Verb.SEARCH -> "搜索"+step.target
        Verb.SCROLL -> if(step.target=="up") "向上滚动" else "向下滚动"
    }

    private fun compile(text:String,serial:Boolean):Plan? {
        val clean=text.trim().removePrefix("本地：").removePrefix("离线：").trim()
        if(clean.isBlank() || clean.length>512 || ExecutionPolicy.risky(clean) || restricted.containsMatchIn(clean) ||
            qualifiedRequest.containsMatchIn(clean)) return null
        val pieces=boundary.split(clean).map { prefix.replaceFirst(it.trim(),"") }.filter { it.isNotBlank() }
            .flatMap { part ->
                val match=splitApp.matchEntire(part)
                if (match==null) listOf(part)
                else {
                    val app=match.groupValues[1].trim()
                        .replaceFirst(Regex("""^(?:在|用|去)"""), "打开")
                    listOf(app,match.groupValues[2].trim())
                }
            }
        if(pieces.size !in 1..10) return null
        val steps=pieces.map { part ->
            val key=part.lowercase(Locale.ROOT)
            when {
                key in arrows -> Step(Verb.SCROLL,arrows.getValue(key))
                key in listOf("返回","返回上一级","后退","back","go back") -> Step(Verb.BACK)
                read.matches(part) -> Step(Verb.READ)
                else -> {
                    val (verb,regex)=listOf(Verb.OPEN to open,Verb.PRESS to press,Verb.CHECK to check,
                        Verb.FIND to find,Verb.SEARCH to search).firstOrNull { it.second.matches(part) } ?: return null
                    val target=regex.matchEntire(part)!!.groupValues[1].trim().trim('「','」','“','”','"','\'').trim()
                    if (target.isBlank() || ordinal.matches(target) || target.contains("://")) return null
                    if (verb == Verb.SEARCH && (target.length > 28 || complexSearchTail.containsMatchIn(target) ||
                        searchFollowUp.containsMatchIn(target))) return null
                    Step(verb,target)
                }
            }
        }
        if(!serial && steps.count{it.verb==Verb.OPEN}>1) return null
        if(steps.indexOfFirst{it.verb==Verb.OPEN}>0) return null
        return Plan(clean,steps)
    }

    // Keep the same privacy and 64-distinct-line limits even for an early match.
    private fun readable(s:UiSnapshot):Sequence<String> = s.elements.asSequence()
        .filter { !it.editable && it.bounds.isValid && !it.resourceId.contains("password",true) }
        .map { it.label.trim() }.filter { it.isNotEmpty() && !restricted.containsMatchIn(it) }
        .distinct().take(64)
    private fun alreadyAtPage(frame:UiSnapshot, target:String, expected:Step?):Boolean {
        if(expected?.verb!=Verb.CHECK) return false
        val key=LocalActionRanker.normalize(target)
        val matches=frame.elements.filter { it.enabled && !it.editable && it.bounds.isValid &&
            LocalActionRanker.normalize(it.label)==key }
        // A selected tab or matching page title plus its navigation label and explicit readback
        // establishes the requested state. This is not evidence for training another click.
        return matches.any { it.selected || (it.checkable && it.checked) } ||
            (matches.any { it.bounds.centerY < 155 } && matches.any { it.bounds.centerY > 700 })
    }
    private fun safe(s:String) = SolPrivacyRedactor.redact(s).take(1600)
    // One compiled numeric boundary check per query, shared by every row and redraw.
    internal class LineQuery(what: String) {
        private val key = LocalActionRanker.normalize(what)
        private val numeric = if (key.isNotEmpty() && key.all(Char::isDigit))
            Regex("(?<![0-9:：.])"+Regex.escape(key)+"(?![0-9:：.][0-9]|[0-9])") else null

        fun matches(text: String): Boolean =
            key.isNotEmpty() && key in text && (numeric == null || numeric.containsMatchIn(text))

        fun first(frame: UiSnapshot): String? =
            readable(frame).firstOrNull { matches(LocalActionRanker.normalize(it)) }

        /**
         * Native-only readback used before requesting a visual capture. An OCR label
         * cannot by itself establish that a native tree contains the requested text.
         */
        fun firstNative(frame: UiSnapshot): String? = frame.elements.asSequence()
            .filter {
                !it.fromOcr && !it.editable && it.bounds.isValid &&
                    !it.resourceId.contains("password", true) &&
                    it.label.isNotBlank() && !restricted.containsMatchIn(it.label)
            }
            .map { it.label.trim() }
            .firstOrNull { matches(LocalActionRanker.normalize(it)) }
    }

    private fun pressName(node:UiElement) = node.label.ifBlank { node.hint }

    // An OCR box is only a label, not proof the control beneath it has that action.
    // A conflicting native control or the keyboard must not receive a coordinate tap.
    private fun obscured(frame:UiSnapshot,target:UiElement):Boolean {
        val b=target.bounds
        if (target.id<=0 || frame.elements.count { it.id==target.id }!=1 ||
            frame.imeVisible && b.centerY>=frame.imeTopNorm) return true
        if (!target.fromOcr && target.clickable) return false
        return frame.elements.any { other ->
            !other.fromOcr && other.id!=target.id && other.bounds.isValid &&
                (other.clickable || other.checkable || other.editable) &&
                b.centerX in other.bounds.left until other.bounds.right &&
                b.centerY in other.bounds.top until other.bounds.bottom &&
                (!other.enabled || other.checkable || other.editable ||
                    pressName(other).isNotBlank() &&
                    LocalActionRanker.normalize(pressName(other))!=LocalActionRanker.normalize(pressName(target)))
        }
    }

    suspend fun run(plan:Plan, driver:OsDriverPort, ranker:LocalActionRanker, policy:SolSensitiveGuard.SensitivePolicy,
                    packageName:String?, pinnedDisplay:Int?=null, alreadyOpen:Boolean=false,
                    gate:suspend ()->Boolean={true}, learning:AppEntryMemory.Context?=null, step:(String)->Unit={}):Outcome? {
        if(plan.steps.first().verb==Verb.OPEN && packageName.isNullOrBlank()) return null
        if(!driver.isConnected()) return null
        val os=SolScopedOsDriver(driver)
        return withContext(SolTaskRun(plan.goal)) {
            var done=0
            var current:UiSnapshot?=null
            var display=pinnedDisplay
            var directRequested=false
            var observedPackage=""
            var pendingFeedback:LocalActionRanker.Choice?=null
            var pendingEntry:AppEntryMemory.Ticket?=null
            var lastObservation:UiSnapshot?=null
            val answers=ArrayList<String>()
            // Only the current plan's FIND/CHECK targets (at most ten) can enter this map.
            // Always check the latest frame. Never cache screen contents or a previous hit.
            val queries=HashMap<String,LineQuery>(4)
            fun queryFor(target:String)=queries.getOrPut(target) { LineQuery(target) }
            fun end(reason:String,canContinue:Boolean=false):Outcome {
                learning?.failed(pendingEntry)
                return Outcome(false,(answers+reason).joinToString("\n"),done,display,canContinue,answers.joinToString("\n"),observedPackage)
            }
            suspend fun observe(visual:Boolean=false, controlsOnly:Boolean=false):UiSnapshot? {
                currentCoroutineContext().ensureActive()
                lastObservation=null
                val pending=plan.steps.getOrNull(done)?.let { if(it.verb==Verb.OPEN) plan.steps.getOrNull(done+1) else it }
                // FIND/CHECK can stay on the cheap native path when the requested
                // text is already present. A missing target still falls through to
                // the normal visual capture so opaque WebView/canvas pages retain
                // their existing coverage.
                val nativeProbe=controlsOnly || !visual && (
                    plan.directQuery!=null || pending?.verb==Verb.FIND || pending?.verb==Verb.CHECK)
                val nodes=if(nativeProbe)os.captureControlPage()
                    else os.captureGroundedSnapshot(visual,false)
                // FIND may scroll immediately, so check a sparse page for canvas text
                // before leaving it. CHECK has its own bounded visual probes. Avoid
                // scanning labels twice on those probes or on a full control tree.
                val snap=if(controlsOnly || visual || nodes!=null && (
                    (nodes.elements.asSequence().filter { it.label.isNotBlank() }.take(2).count()==2 &&
                        (pending?.verb!=Verb.FIND || !nodes.isSparseOrVisual)) ||
                        pending!=null && (pending.verb==Verb.FIND || pending.verb==Verb.CHECK) &&
                            queryFor(pending.target).firstNative(nodes)!=null ||
                        pending?.verb==Verb.PRESS && nodes.elements.any {
                            it.enabled && it.clickable && !it.fromOcr && !it.editable && !it.checkable &&
                                it.bounds.isValid && pressName(it).trim().equals(pending.target,true)
                        })) nodes ?: return null
                    else os.captureGroundedSnapshot(true,false) ?: nodes ?: return null
                if(display!=null && snap.displayId!=display) return null
                if(snap.pkg.isBlank() || (!packageName.isNullOrBlank() && !snap.pkg.equals(packageName,true))) return null
                if(snap.elements.none { it.bounds.isValid }) return null
                display=snap.displayId
                observedPackage=snap.pkg
                lastObservation=snap
                return snap
            }
            suspend fun next(before:UiSnapshot?,scroll:Boolean=false):UiSnapshot? {
                val deadline=System.nanoTime()+(if(before==null) 3200L else 1150L)*1_000_000L
                var attempts=0
                do {
                    if (!gate()) return null
                    val snap=observe()
                    if (snap!=null && (before==null || AppSwitchGuard.meaningfulChange(before,snap) ||
                        (scroll && SolUiStateDiff.hasSubstantialBoundsShift(before.elements,snap.elements)))) return snap
                    val remaining=(deadline-System.nanoTime())/1_000_000L
                    if(remaining<=0)break
                    // Wake on actual UI changes and back off if a page remains unchanged.
                    val wait=minOf(remaining,(if(snap==null) 72L else 48L)+attempts*16L,160L)
                    val start=System.nanoTime()
                    os.awaitForegroundChange(wait)
                    if(System.nanoTime()-start<5_000_000L)delay(minOf(16L,wait))
                } while(++attempts<32 && System.nanoTime()<deadline)
                return null
            }
            // Stop on the requested state, not the first animation, cursor or clock change.
            // Event-driven waits do not repeat the gesture or accept evidence from another display.
            suspend fun awaitEvidence(before:UiSnapshot, check:Step, pressed:String?):UiSnapshot? {
                val query=queryFor(check.target)
                val oldLines=if (pressed==null) emptySet() else readable(before).mapTo(HashSet(), LocalActionRanker::normalize)
                fun confirms(fresh:UiSnapshot):Boolean {
                    var matched=false
                    for (line in readable(fresh)) {
                        val text=LocalActionRanker.normalize(line)
                        if (!query.matches(text)) continue
                        if (pressed == null || text !in oldLines) return true
                        matched=true
                    }
                    if (!matched || pressed == null) return false
                    return alreadyAtPage(fresh,pressed,check) ||
                        (before.activity.isNotBlank() && fresh.activity.isNotBlank() && before.activity!=fresh.activity)
                }
                val deadline=System.nanoTime()+3_200_000_000L
                var attempt=0
                do {
                    if(!gate()) return null
                    if(attempt>0) os.awaitForegroundChange((45L*attempt).coerceAtMost(200L))
                    if(!gate()) return null
                    // An exact readback on the owned display needs no bitmap or OCR.
                    // Keep bounded visual probes for canvas controls and delayed text.
                    val probe = attempt++
                    val native = observe(controlsOnly=true)
                    if(native != null) {
                        if(native.pkg!=before.pkg || native.displayId!=before.displayId) return null
                        if(confirms(native)) return native
                    }
                    if(probe==1 || probe==4 || probe==8 || probe==11 ||
                        probe==0 && (native==null || native.elements.count { it.label.isNotBlank() }<2)) {
                        if(!gate() || System.nanoTime()>=deadline) return null
                        val fresh = observe(visual=true) ?: continue
                        if(fresh.pkg!=before.pkg || fresh.displayId!=before.displayId) return null
                        if(confirms(fresh)) return fresh
                    }
                } while(attempt<12 && System.nanoTime()<deadline)
                return null
            }
            fun requiresHandoff(frame:UiSnapshot) = frame.pkg.startsWith("ai.sol.next") ||
                frame.pkg=="com.android.systemui" || SolSensitiveGuard.isFinancePackageOrName(frame.pkg) ||
                SolSensitiveGuard.isPaymentScreen(frame.ocrSummary+"\n"+frame.elements.joinToString("\n"){ it.label })

            // A loading view is not terminal. Refresh observations only, on the same page and display.
            suspend fun refresh(before:UiSnapshot, ready:(UiSnapshot)->Boolean):UiSnapshot? {
                val deadline=System.nanoTime()+1_600_000_000L
                for (attempt in 0..3) {
                    if (!gate() || System.nanoTime()>=deadline) return null
                    if (attempt>0) os.awaitForegroundChange(65L*attempt)
                    if (!gate()) return null
                    val fresh=observe(visual=attempt>0) ?: continue
                    if (fresh.pkg!=before.pkg || fresh.displayId!=before.displayId ||
                        fresh.activity!=before.activity || requiresHandoff(fresh)) return null
                    if (ready(fresh) && gate()) return fresh
                }
                return null
            }

            for ((index,cmd) in plan.steps.withIndex()) {
                if(!gate()) return@withContext end("指令已变化，请按当前页面继续。")
                step("${index+1}/${plan.steps.size} · ${cmd.verb.name.lowercase()}")
                if (cmd.verb==Verb.OPEN) {
                    if(SolSensitiveGuard.evaluateAppEntry(cmd.target,policy=policy)?.requiresConfirmation==true)
                        return@withContext end("打开目标应用需要确认。")
                    if(!alreadyOpen) {
                        val query=plan.directQuery
                        val foreground=os.currentForegroundPackage().equals(packageName,true)
                        if(query!=null && packageName!=null) {
                            val visible=if(foreground)observe() else null
                            if(visible!=null && VerifiedSearch.resultEvidence(visible,query)!=null) {
                                current=visible
                            } else {
                                if(!gate())return@withContext end("任务目标已变化。")
                                directRequested=os.launchSearch(cmd.target,packageName,query)
                            }
                        }
                        if(!foreground && !directRequested && gate()) os.openApp(cmd.target)
                    }
                    current=current ?: next(null) ?: return@withContext end("目标应用尚未显示有效页面。")
                    answers+="已打开 ${cmd.target}"
                    done++
                    continue
                }
                var frame=current ?: next(null) ?: return@withContext end("没有可核验的页面。")
                if(requiresHandoff(frame))
                    return@withContext end("当前页面需要人工核对。")
                when(cmd.verb) {
                    Verb.OPEN -> Unit
                    Verb.READ -> {
                        var lines=readable(frame).joinToString("\n")
                        if(lines.isEmpty()) {
                            frame=refresh(frame) { readable(it).any() }
                                ?: return@withContext end("页面暂无可读取内容。",true)
                            lines=readable(frame).joinToString("\n")
                        }
                        answers+=safe(lines)
                    }
                    Verb.FIND,Verb.CHECK -> {
                        val query=queryFor(cmd.target)
                        var hit=query.first(frame)
                        if (cmd.verb==Verb.CHECK && hit==null) {
                            frame=awaitEvidence(frame,cmd,null) ?: return@withContext end("未找到「${cmd.target}」。",true)
                            hit=query.first(frame)
                        }
                        if(cmd.verb==Verb.FIND && hit==null) {
                            val seen=mutableSetOf<String>()
                            for(page in 1..4) {
                                if(hit!=null || !seen.add(readable(frame).joinToString("\n")) || !gate()) break
                                val r=os.groundedScroll("down")
                                if(!r.ok || r.scrollState=="AT_EDGE") break
                                frame=next(frame,scroll=true) ?: break
                                hit=query.first(frame)
                            }
                        }
                        if(hit==null) return@withContext end("未找到「${cmd.target}」。",true)
                        if (!gate()) return@withContext end("任务已切换，当前结果待核验。")
                        pendingFeedback?.let { ranker.feedback(it,true) }
                        learning?.verified(pendingEntry)
                        pendingEntry=null
                        pendingFeedback=null
                        answers+="已找到 "+safe(hit)
                    }
                    Verb.PRESS -> {
                        if(alreadyAtPage(frame,cmd.target,plan.steps.getOrNull(index+1))) {
                            current=frame
                            answers+="已在「${cmd.target}」页面"
                            done++
                            continue
                        }
                        val follow=plan.steps.getOrNull(index+1)
                        val missing="无法唯一定位「${cmd.target}」，请补充控件名称。"
                        val operation=AppEntryMemory.operation("press",cmd.target)
                        var ambiguous=false
                        fun unique(snapshot:UiSnapshot):LocalActionRanker.Choice? {
                            val ranked=ranker.candidates(snapshot,cmd.target)
                            val choice=ranker.chooseRanked(ranked)
                            val name=LocalActionRanker.normalize(choice?.element?.let(::pressName) ?: cmd.target)
                            val anchors=snapshot.elements.asSequence().filter {
                                it.enabled && it.clickable && it.bounds.isValid &&
                                    LocalActionRanker.normalize(pressName(it))==name
                            }.map { ControlAnchor.resolve(snapshot,it) }.distinctBy { it.id }.toList()
                            // Close neighbours can be two independent buttons. Only merge
                            // an OCR echo with its proven native anchor, never by distance.
                            if(anchors.size>1) {
                                val match=if (name==LocalActionRanker.normalize(cmd.target) &&
                                    anchors.none { it.fromOcr || it.editable || it.checkable })
                                    learning?.choose(snapshot,operation,anchors) else null
                                if(match==null) { ambiguous=true; return null }
                                return ranked.singleOrNull { it.element==match }
                            }
                            val native=anchors.singleOrNull()?.takeIf { !it.fromOcr && !it.editable && !it.checkable }
                            if (native!=null && choice?.element!=native && name==LocalActionRanker.normalize(cmd.target))
                                return ranked.singleOrNull { it.element==native }
                            return choice
                        }
                        val initial=unique(frame)
                        if(ambiguous) return@withContext end(missing)
                        if(initial==null) {
                            frame=refresh(frame) { unique(it)!=null || ambiguous } ?: return@withContext end(missing,true)
                            if(ambiguous) return@withContext end(missing)
                        }
                        var selected=initial ?: unique(frame) ?: return@withContext end(missing)
                        var relocated=false
                        var trial:ScreenExperience.Trial?
                        while(true) {
                            val target=selected.element
                            if(obscured(frame,target)) return@withContext end("目标被遮挡或控件标识不唯一，未发出点击。")
                            val label=pressName(target)
                            if(restricted.containsMatchIn(label) || ExecutionPolicy.risky(label) ||
                                SolSensitiveGuard.evaluateAction("ui_click",label,frame.pkg,frame.ocrSummary,policy)?.requiresConfirmation==true)
                                return@withContext end("该操作需要人工确认。")
                            if(!gate() || !os.currentForegroundPackage().equals(frame.pkg,true)) return@withContext end("页面发生变化。")
                            trial=learning?.experience?.begin(frame,cmd,follow)
                            if(trial?.avoidRepeat==true)
                                return@withContext end("同一页面连续两次未核验该点击，已暂停重试，请换入口或稍后再试。")
                            pendingEntry=learning?.ticket(frame,operation,target)
                            lastObservation=null
                            val result=os.clickObserved(frame,id=target.id)
                            if(result.ok) break
                            // Only the driver's explicit pre-dispatch miss allows re-acquisition.
                            val stale=result.method=="stale_handle_blocked"
                            if(relocated || (!stale && result.method!="missing_handle") || result.tappedCoord!=null || result.escalatedToGesture)
                                return@withContext end(when(result.method) {
                                    "target_occluded" -> "目标被遮挡，未发出点击。"
                                    "stale_handle_blocked" -> "目标再次变化，已停止点击。"
                                    "window_changed" -> "窗口发生变化，已停止点击。"
                                    else -> "操作未核验，不重复点击。"
                                })
                            val before=frame
                            frame=refresh(frame) { page -> page.snapshotId!=before.snapshotId &&
                                unique(page)?.element?.id?.let { id->stale || id!=target.id }==true }
                                ?: return@withContext end(missing)
                            val replacement=unique(frame) ?: return@withContext end(missing)
                            val newTarget=replacement.element
                            if(ambiguous || frame.widthPx!=before.widthPx || frame.heightPx!=before.heightPx ||
                                newTarget.fromOcr!=target.fromOcr || newTarget.clickable!=target.clickable ||
                                newTarget.resourceId!=target.resourceId || newTarget.role!=target.role ||
                                newTarget.bounds.centerDistanceTo(target.bounds)>48 ||
                                LocalActionRanker.normalize(pressName(newTarget))!=LocalActionRanker.normalize(pressName(target)))
                                return@withContext end(missing)
                            selected=replacement
                            relocated=true
                        }
                        val e=selected.element
                        val after=if(follow?.verb==Verb.CHECK) awaitEvidence(frame,follow,cmd.target) else next(frame)
                        val owned=gate()
                        if(owned) trial?.observe(after ?: lastObservation,after!=null)
                        if(after==null || !owned) return@withContext end("点击已发出，未看到预期结果，不重复点击。")
                        if(follow?.verb==Verb.CHECK) {
                            pendingFeedback=selected
                        } else if (after.activity!=frame.activity || after.elements.any { it.selected && it.label==e.label }) {
                            ranker.feedback(selected,true)
                            if(!e.selected && after.elements.any {it.selected && it.label==e.label && it.resourceId==e.resourceId})learning?.verified(pendingEntry)
                            pendingEntry=null
                        } else {
                            pendingEntry=null
                        }
                        frame=after
                        answers+="已点击 ${cmd.target}"
                    }
                    Verb.SCROLL,Verb.BACK -> {
                        if(!gate()) return@withContext end("任务已暂停。")
                        val trial=learning?.experience?.begin(frame,cmd)
                        lastObservation=null
                        val action=if(cmd.verb==Verb.BACK) os.groundedNavigate("back") else os.groundedScroll(cmd.target)
                        if(!action.ok) return@withContext end("页面未移动。")
                        val moved=next(frame,scroll=cmd.verb==Verb.SCROLL)
                        if(trial!=null && gate()) trial.observe(moved ?: lastObservation,moved!=null)
                        frame=moved ?: return@withContext end("页面未变化，已停止。")
                        answers+=if(cmd.verb==Verb.BACK)"已返回" else "页面已滚动"
                    }
                    Verb.SEARCH -> {
                        val result=VerifiedSearch.run(frame,cmd.target,os,gate,directRequested=directRequested,learning=learning)
                        frame=result.frame ?: return@withContext end(result.reason,!result.dispatchUncertain && !directRequested)
                        answers+=safe(result.evidence ?: return@withContext end("未看到已核验的新搜索结果。"))
                    }
                }
                current=frame
                done++
            }
            if(!gate()) return@withContext end("任务目标已变化，请继续核对。")
            Outcome(done==plan.steps.size,answers.joinToString("\n").take(2800),done,display)
        }
    }
}
