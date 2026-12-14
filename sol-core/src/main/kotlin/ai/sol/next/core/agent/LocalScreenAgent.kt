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
    data class Outcome(val verified:Boolean,val reply:String,val completed:Int)
    private val prefix=Regex("""^(?:请帮我|你帮我|你给我|请给我|给我|帮我|麻烦你|请|please\s+|本地执行[：:]?|离线执行[：:]?)\s*""",RegexOption.IGNORE_CASE)
    private val boundary=Regex("""(?:[，,。；;\n]+|然后|接着|之后|再(?=打开|点击|点开|查看|滑|返回)|\s+(?:and then|then)\s+|\s*→\s*)""",RegexOption.IGNORE_CASE)
    private val open=Regex("""^(?:打开|进入|启动|open\s+|launch\s+)(.{1,72})$""",RegexOption.IGNORE_CASE)
    private val press=Regex("""^(?:点击|点按|点开|选择|tap\s+|click\s+)(.{1,64})$""",RegexOption.IGNORE_CASE)
    private val find=Regex("""^(?:找到|查找|定位|find\s+|locate\s+)(.{1,54})$""",RegexOption.IGNORE_CASE)
    private val check=Regex("""^(?:确认显示|检查是否有|查看是否有|确认页面包含|verify\s+|check for\s+)(.{1,64})$""",RegexOption.IGNORE_CASE)
    private val read=Regex("""^(?:读屏|识别当前屏幕|(?:读取|查看)(?:当前)?(?:页面|屏幕|界面)(?:文字|内容)?|提取(?:当前)?(?:页面|屏幕)文字|read (?:the )?(?:page|screen)|extract text)$""",RegexOption.IGNORE_CASE)
    private val search=Regex("""^(?:搜索|搜一下|搜|检索|search (?:for )?)(.{1,72})$""",RegexOption.IGNORE_CASE)
    private val complexSearchTail=Regex("""找(?:个|一家|几家|一下)?(?:商家|店铺|店家|客服|老板)|询(?:询)?价|问(?:一下|问)?(?:价格|报价|价钱|客服|商家)|咨询|联系(?:商家|客服)|聊(?:一)?聊|比价|对比|筛选|排序|挑(?:一个|选)|选(?:一个|择)|看(?:评价|评论|详情)|加(?:入)?购|下单|预订|预定|规划|安排|帮我|并且|并(?=找|问|看|买|发|聊|查|对比|筛选)|(?:inquire|ask\s+(?:price|seller)|compare|contact\s+seller|order|book|plan\b)""",RegexOption.IGNORE_CASE)
    private val restricted=Regex("""密码|验证码|授权|付款|支付|登录|转账|购买|取消订单|发送|移除|清空|重置|卸载|允许|确认订单|订阅|充值|兑换|分享|领取|保存|[Pp]assword|pin code|one.time|passcode|sign in|permission|checkout|allow|subscribe|erase|reset|install|confirm|save|share""",RegexOption.IGNORE_CASE)
    private val splitApp=Regex("""^((?:打开|进入|启动)[\p{L}\d._-]{2,26}?)(?:里|中|并)?((?:搜索|搜一下|检索|点击|查找|读取|查看(?=(?:当前)?(?:页面|屏幕|界面)(?:文字|内容)?$)|找到).+)$""")
    private val ordinal=Regex("""^(?:第?[一二三四五六七八九十\d]+个|这[个里]|它|任意|随便|全部|first|any|it)$""",RegexOption.IGNORE_CASE)
    private val arrows=mapOf("下滑" to "down","向下滑动" to "down","往下滑" to "down","向下滚动" to "down",
        "向下滑" to "down","上滑" to "up","往上滑" to "up","向上滑动" to "up","向上滚动" to "up",
        "scroll down" to "down","scroll up" to "up","下一页" to "down","上一页" to "up")
    val screenOnly=Regex("""^(?:读屏|识别当前屏幕|提取当前屏幕文字|read screen)$""",RegexOption.IGNORE_CASE)
    fun parse(text:String):Plan? {
        val clean=text.trim().removePrefix("本地：").removePrefix("离线：").trim()
        if(clean.isBlank() || clean.length>512 || ExecutionPolicy.risky(clean) || restricted.containsMatchIn(clean)) return null
        val pieces=boundary.split(clean).map { prefix.replaceFirst(it.trim(),"") }.filter { it.isNotBlank() }
            .flatMap { part -> splitApp.matchEntire(part)?.groupValues?.drop(1) ?: listOf(part) }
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
                    if (verb == Verb.SEARCH && (target.length > 28 || complexSearchTail.containsMatchIn(target))) return null
                    Step(verb,target)
                }
            }
        }
        if(steps.count{it.verb==Verb.OPEN}>1) return null
        if(steps.indexOfFirst{it.verb==Verb.OPEN}>0) return null
        return Plan(clean,steps)
    }

    private fun readable(s:UiSnapshot):List<String> = s.elements.asSequence()
        .filter { !it.editable && it.bounds.isValid && !it.resourceId.contains("password",true) }
        .map { it.label.trim() }.filter { it.isNotEmpty() && !restricted.containsMatchIn(it) }
        .distinct().take(64).toList()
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
    private fun matchesLine(line:String,needle:String):Boolean {
        if (needle.isEmpty()) return false
        val text=LocalActionRanker.normalize(line)
        if (!needle.all(Char::isDigit)) return needle in text
        // Exact numeric token. A price of 50900 or a wall clock showing 10:00 is not a new "00".
        return Regex("(?<![0-9:：.])"+Regex.escape(needle)+"(?![0-9:：.][0-9]|[0-9])").containsMatchIn(text)
    }
    private fun findLine(frame:UiSnapshot,what:String):String? {
        val needle=LocalActionRanker.normalize(what)
        return readable(frame).firstOrNull { matchesLine(it,needle) }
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
            var pendingFeedback:LocalActionRanker.Choice?=null
            var pendingEntry:AppEntryMemory.Ticket?=null
            val answers=ArrayList<String>()
            fun end(reason:String):Outcome {
                learning?.failed(pendingEntry)
                return Outcome(false,(answers+reason).joinToString("\n"),done)
            }
            suspend fun observe(visual:Boolean=false):UiSnapshot? {
                currentCoroutineContext().ensureActive()
                val nodes=if(!visual && plan.directQuery!=null)os.captureControlPage()
                    else os.captureGroundedSnapshot(visual,false)
                val snap=if(visual || nodes!=null && nodes.elements.count { it.label.isNotBlank() }>=2) nodes ?: return null
                    else os.captureGroundedSnapshot(true,false) ?: nodes ?: return null
                if(display!=null && snap.displayId!=display) return null
                if(snap.pkg.isBlank() || (!packageName.isNullOrBlank() && !snap.pkg.equals(packageName,true))) return null
                if(snap.elements.none { it.bounds.isValid }) return null
                display=snap.displayId
                return snap
            }
            suspend fun next(before:UiSnapshot?):UiSnapshot? {
                val deadline=System.nanoTime()+(if(before==null) 3200L else 1150L)*1_000_000L
                do {
                    if (!gate()) return null
                    val snap=observe()
                    if (snap!=null && (before==null || SolUiStateDiff.compute(before,snap).changed)) return snap
                    delay(if(snap==null) 72 else 48)
                } while(System.nanoTime()<deadline)
                return null
            }
            // Stop on the requested state, not the first animation, cursor or clock change.
            // Event-driven waits do not repeat the gesture or accept evidence from another display.
            suspend fun awaitEvidence(before:UiSnapshot, check:Step, pressed:String?):UiSnapshot? {
                val oldHit=if(pressed!=null) findLine(before,check.target) else null
                val oldLines=if(oldHit==null) emptySet() else readable(before).map(LocalActionRanker::normalize).toSet()
                val needle=LocalActionRanker.normalize(check.target)
                val deadline=System.nanoTime()+3_200_000_000L
                var attempt=0
                do {
                    if(!gate()) return null
                    if(attempt>0) os.awaitForegroundChange((45L*attempt).coerceAtMost(200L))
                    if(!gate()) return null
                    val fresh=observe(visual=attempt++>0) ?: continue
                    if(fresh.pkg!=before.pkg || fresh.displayId!=before.displayId) return null
                    val matches=readable(fresh).filter { matchesLine(it,needle) }
                    if(matches.isEmpty()) continue
                    if(pressed==null || matches.any { LocalActionRanker.normalize(it) !in oldLines } ||
                        alreadyAtPage(fresh,pressed,check) ||
                        (before.activity.isNotBlank() && fresh.activity.isNotBlank() && before.activity!=fresh.activity)) return fresh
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
                            if(visible==null || VerifiedSearch.resultEvidence(visible,query)==null) {
                                if(!gate())return@withContext end("任务目标已变化。")
                                directRequested=os.launchSearch(cmd.target,packageName,query)
                            }
                        }
                        if(!foreground && !directRequested && gate()) os.openApp(cmd.target)
                    }
                    current=next(null) ?: return@withContext end("目标应用尚未显示有效页面。")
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
                        var lines=readable(frame)
                        if(lines.isEmpty()) {
                            frame=refresh(frame) { readable(it).isNotEmpty() }
                                ?: return@withContext end("页面暂无可读取内容。")
                            lines=readable(frame)
                        }
                        answers+=safe(lines.joinToString("\n"))
                    }
                    Verb.FIND,Verb.CHECK -> {
                        var hit=findLine(frame,cmd.target)
                        if (cmd.verb==Verb.CHECK && hit==null) {
                            frame=awaitEvidence(frame,cmd,null) ?: return@withContext end("未找到「${cmd.target}」。")
                            hit=findLine(frame,cmd.target)
                        }
                        if(cmd.verb==Verb.FIND) {
                            val seen=mutableSetOf<String>()
                            for(page in 1..4) {
                                if(hit!=null || !seen.add(readable(frame).joinToString("\n")) || !gate()) break
                                val r=os.groundedScroll("down")
                                if(!r.ok || r.scrollState=="AT_EDGE") break
                                frame=next(frame) ?: break
                                hit=findLine(frame,cmd.target)
                            }
                        }
                        if(hit==null) return@withContext end("未找到「${cmd.target}」。")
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
                        fun unique(snapshot:UiSnapshot):LocalActionRanker.Choice? {
                            fun remembered():LocalActionRanker.Choice? {
                                val candidates=ranker.candidates(snapshot,cmd.target).filter {
                                    LocalActionRanker.normalize(it.element.label)==LocalActionRanker.normalize(cmd.target)
                                }
                                val match=learning?.choose(snapshot,operation,candidates.map {it.element}) ?: return null
                                return candidates.singleOrNull {it.element==match}
                            }
                            val choice=ranker.choose(snapshot,cmd.target) ?: return remembered()
                            val name=LocalActionRanker.normalize(choice.element.label)
                            if(snapshot.elements.any { it.id!=choice.element.id && it.enabled && it.clickable && it.bounds.isValid &&
                                LocalActionRanker.normalize(it.label)==name && it.bounds.centerDistanceTo(choice.element.bounds)>28 })
                                return remembered()
                            return choice
                        }
                        val initial=unique(frame)
                        if(initial==null) {
                            frame=refresh(frame) { unique(it)!=null } ?: return@withContext end(missing)
                        }
                        var selected=initial ?: unique(frame) ?: return@withContext end(missing)
                        var relocated=false
                        while(true) {
                            val target=selected.element
                            if(restricted.containsMatchIn(target.label) || ExecutionPolicy.risky(target.label) ||
                                SolSensitiveGuard.evaluateAction("ui_click",target.label,frame.pkg,frame.ocrSummary,policy)?.requiresConfirmation==true)
                                return@withContext end("该操作需要人工确认。")
                            if(!gate() || !os.currentForegroundPackage().equals(frame.pkg,true)) return@withContext end("页面发生变化。")
                            pendingEntry=learning?.ticket(frame,operation,target)
                            val result=os.clickObserved(frame,id=target.id)
                            if(result.ok) break
                            // Only the driver's explicit pre-dispatch miss allows re-acquisition.
                            if(relocated || result.method!="missing_handle" || result.tappedCoord!=null || result.escalatedToGesture)
                                return@withContext end("操作未核验，不重复点击。")
                            frame=refresh(frame) { unique(it)?.element?.id?.let { id->id!=target.id }==true }
                                ?: return@withContext end(missing)
                            val replacement=unique(frame) ?: return@withContext end(missing)
                            val newTarget=replacement.element
                            if(newTarget.id==target.id || newTarget.resourceId!=target.resourceId ||
                                (target.resourceId.isBlank() && newTarget.bounds.centerDistanceTo(target.bounds)>48) ||
                                LocalActionRanker.normalize(newTarget.label)!=LocalActionRanker.normalize(target.label))
                                return@withContext end(missing)
                            selected=replacement
                            relocated=true
                        }
                        val e=selected.element
                        val after=if(follow?.verb==Verb.CHECK) awaitEvidence(frame,follow,cmd.target) else next(frame)
                        if(after==null || !gate()) return@withContext end("操作未核验，不重复点击。")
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
                        val action=if(cmd.verb==Verb.BACK) os.groundedNavigate("back") else os.groundedScroll(cmd.target)
                        if(!action.ok) return@withContext end("页面未移动。")
                        frame=next(frame) ?: return@withContext end("页面未变化，已停止。")
                        answers+=if(cmd.verb==Verb.BACK)"已返回" else "页面已滚动"
                    }
                    Verb.SEARCH -> {
                        val result=VerifiedSearch.run(frame,cmd.target,os,gate,directRequested=directRequested,learning=learning)
                        frame=result.frame ?: return@withContext end(result.reason)
                        answers+=safe(result.evidence ?: return@withContext end("未看到已核验的新搜索结果。"))
                    }
                }
                current=frame
                done++
            }
            if(!gate()) return@withContext end("任务目标已变化，请继续核对。")
            Outcome(done==plan.steps.size,answers.joinToString("\n").take(2800),done)
        }
    }
}
