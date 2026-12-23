package ai.sol.next.core.graph

import ai.sol.next.core.agent.FeedBrowse
import ai.sol.next.core.agent.HostedGameEntry

/** Decide what owns one submitted message. A mode selection is never carried over from an earlier turn. */
object UnifiedInput {
    enum class Route { CHAT, TASK, STEER, ADD }
    private val remaining=Regex("""(?:还有|还剩|剩余|当前|这个任务|已完成).{0,18}(?:几步|哪几步|多少步|哪些步骤|完成了多少|什么时候完成)|(?:什么时候|多久|何时).{0,14}(?:完成|做好|结束|办好)""")
    private val status=Regex("""^(?:现在|目前|请问|说下|看看|当前任务|任务)?(?:进度|进度如何|到哪了|做到哪了|办到哪了|还差什么|还有几步|完成了[吗没]|做完了吗|执行到哪一步了|汇报目前进展|进展如何|какой прогресс|what(?:'s| is) the progress|how(?:'s| is) it going|progress|task status|статус(?: задачи)?|как продвигается|что осталось)[?？!！。.]*$""",RegexOption.IGNORE_CASE)
    private val extra=Regex("""^(?:另(?:外|开|起)|同时(?:再|帮)|再帮我|追加任务|新任务|并行(?:再|帮)|also\b|in parallel\b|another task\b|отдельно\b|ещё одна задача|параллельно\b)""",RegexOption.IGNORE_CASE)
    private val amend=Regex("""^(?:等等|不对|换成|重来|继续|停止|暂停|取消|接管|交还|切回|别|改[到成为一下]|不要|只要|加上|补充|预算|限制|剩下|改用|优先|就选|第[一二三四五六七八九十0-9]|只看|选|use .+ instead|change (?:it|the|my)|switch to|pause|resume|stop|cancel|instead|пауза|отмени|замени|продолжи|только )""",RegexOption.IGNORE_CASE)
    private val explain=Regex("""^(?:请问|请)?(?:如何|怎么|怎样|为什么|能否介绍|什么是|解释|举例|讨论|假设|你能不能解释|教我|翻译|帮我翻译|写一段|帮我写一段|有哪些|how (?:do|can|to|would)|why |what |explain |describe |translate |как |что |почему |объясни |переведи )""",RegexOption.IGNORE_CASE)
    private val operation=Regex("""^(?:(?:请|帮我|麻烦|帮忙|你|在手机上|给我|现在|直接|先|去|再|用手机|能否|可以|能不能)\s*+){0,8}(?:打开|切换到|启动|点击|点开|长按|滑动|向[上下左右]滑|滚动|输入|截屏|截图|读取屏幕|读屏|下拉|返回桌面|拖动|把.{1,25}(?:调到|调成|打开|关闭)|调高|调低|关闭应用|设置闹钟|提醒我|导航到|搜索附近|拨打|查一下手机|查询手机|在.{1,20}(?:里|中|上)(?:搜|查|找|比|打开|浏览)|使用.{1,16}(?:应用|软件|App))|^(?:(?:please|could you|can you)\s+)?(?:open|launch|tap|swipe|scroll|switch to|press|take a screenshot|set an alarm|remind me|show my screen)\b|^(?:открой|запусти|нажми|проведи|прокрути|напомни|сделай скриншот)\b""",RegexOption.IGNORE_CASE)
    // Match intent separately from the object of the request. A quoted instruction, a report
    // about a past attempt or a question about a feature must not activate a device.
    private val prefix=Regex("""^(?:(?:麻烦你|麻烦|劳驾|请你|请|帮我|替我|给我|你|可以|能不能|能否|能|先|去|现在|直接|在手机上|用手机|帮忙)\s*){1,8}""")
    private val meta=Regex("""^(?:不要|我不想|别帮我|别打开|不用|请勿|禁止|假如|假设|举个例子|写一[段篇份个]|(?:我|用户|他|有人)(?:刚才|之前|昨天)?(?:说|问|发了|输入|反馈)|这(?:个|句)(?:指令|命令|提示词)|[“‘「『"'\x60])|(?:这句话|这条指令|这个提示词|他给我回|它给我回|为什么会|是什么意思|什么意思|怎么回事|失败了怎么办|打不开怎么办)|^(?:do not|don't|never|why|explain|translate|how to|how do|how can|what does|не открывай|не выполняй)\b""",RegexOption.IGNORE_CASE)
    private val askAbout=Regex("""^(?:怎么|如何|怎样|为啥|为什么|解释|介绍|教我|说说|讲讲|帮我写|写个|写一段|翻译)|(?:怎么玩|怎么用|怎么打开|怎么玩儿|如何操作|怎么操作|为什么打不开|怎么进去|值得玩吗|好玩吗|有什么用|的意思)[呢吗啊呀?？.!！。]*$""")
    private val actionStart=Regex("""^(?:打开|启动|进入|点击|搜索|(?:在|用|去).{1,18}(?:里|中|上)?(?:搜|查询|打开|播放|点击|滑动|查找))""")
    private val readOnly=Regex("""(?:不要执行|别操作手机|不要操作|不需要操作|只解释|只说说|只要攻略|仅说明|只问|do not execute|do not operate)""",RegexOption.IGNORE_CASE)
    private val appAction=Regex("""^(?:在|用|通过|去|上|到|从|进入|切到|切换到|帮我用)?(.{1,36}?)(?:里|中|上|内|帮我|给我)?(?:搜(?:索|一下)?|查(?:询|一下)?|找|比价|询价|播放|刷|浏览|下单|预约|签到|打卡|导航|设置|下载|发送|发给|查看|检查|读取|收藏|拍照|打开|玩|跑日常|做任务|领任务|订票|叫车|买票|转发|导出|整理|添加)(.*)$""",RegexOption.IGNORE_CASE)
    private val deviceVerb=Regex("""^(?:切到|(?:往|向)?[上下左右][划滑](?:一下|动)?|滑一下|返回上[一级页]|双击|选中|放大屏幕|缩小屏幕|截个图|拍张照|拍一张照|录屏|清理通知|返回上一级|回到桌面|接管当前|切换应用|发短信给|打电话给|给.{1,24}(?:打个?电话|发(?:一条)?短信)|(?:把|将).{1,36}(?:添加到日历|保存到相册|设为壁纸|设为闹钟|设到|调到|调成|调亮|调暗|调出来|静音))""")
    private val gameVerb=Regex("""^(?:(?:帮我|给我|代我|替我)?(?:玩(?:一下|一玩|会儿|一会儿)?|代玩)|(?:打|来)(?:一|两|三|[0-9]+)(?:把|局|轮))\s*[《「“]?(.{2,48}?)[》」”]?[。!！?？]*$""")
    private val international=Regex("""^(?:(?:could you|would you|can you|please)\s++){0,8}(?:set (?:a |an |the )?(?:timer|reminder|alarm)\b|play (?:one|a|[0-9]+) (?:round|game|match)s? of |search (?:for .+ )?(?:in|on) |swipe (?:up|down)|take a photo|turn (?:on|off) (?:bluetooth|wi-?fi))|^(?:ouvre |öffne |apri |abre |abra |افتح |joue une partie de |lance (?:le jeu |l.application )|juega una partida de |abre la aplicaci[oó]n |сыграй (?:партию|один раунд) в |запусти игру )|^.{1,36}(?:を開いて|を起動して|を一回プレイして|열어줘|실행해줘)[。!！]?$""",RegexOption.IGNORE_CASE)
    private val disjunction=Regex("""^(?:另(?:外|开|起)|同时|还(?:有|要|想)|再(?:帮我|给我)|顺便|追加|新任务|并行|单独|独立|also\b|in parallel\b|another task\b|отдельно\b|ещ[её] одна задача)""",RegexOption.IGNORE_CASE)
    private val friendly=Regex("""^(?:你好|在吗|谢谢|辛苦了|早上好|嗨|多谢|晚安|hello|hi|thanks|thank you|привет|спасибо)(?:[，, !！。.]+(?:谢谢|辛苦了|多谢|再见|晚安))?[?？!！。.]*$""",RegexOption.IGNORE_CASE)
    private val discussion=Regex("""(?:(?:你|您)?(?:认为|觉得|怎么看|如何评价)|(?:能否|能不能|可以)?(?:用.{1,25})?(?:解释|概括|举例|形容|讲解|说明)(?:什么|一下|下|一个|这个|原理)|想了解|想问|想知道|想听(?:一)?个|(?:有人|他|她|朋友|同事|客服)说|解释(?:一下|下)|(?:昨天|上次|刚刚|之前|刚才).{0,16}(?:让|叫|请).{0,10}(?:它|他|助手|你)|原理|(?:怎么|如何|怎样)(?:用|操作|设置|开启|关闭|进入)|会不会|能否同时|能同时|能.{0,8}多少|适不适合|有没有必要|上次|为什么|软件里写|界面上写|整理一份|列一份|写一份|给.{0,8}建议|翻译成|改写成|[“「].{1,160}[”」].{0,12}(?:改|意思|翻译|解释)|\b(?:explain|meaning of|what is|how (?:do|can|to)|describe|объясни|расскажи|что такое|expliquer|comment faire)\b|方法を教えて)""",RegexOption.IGNORE_CASE)
    private val question=Regex("""^(?:想知道|我想知道|请教|请问一下|问一下|咨询|给我讲|讲个|讲一个|聊聊|说个|帮我写|推荐几|写一|为我写|tell me |write |расскажи |объясни )|(?:怎么样|怎么回事|哪些|什么(?:意思|概念|区别|原因|情况)|为什么|有什么|是什么意思|值不值得|好不好|该不该|能否介绍)""", RegexOption.IGNORE_CASE)
    private val conditional=Regex("""^(?:如果|要是|若是?|当|等到|一旦).{1,90}?(?:就|则|时|之后|以后|[，,])\s*(.{1,240})$""")
    private val scheduled=Regex("""^(?:今|明|后|每|周|下周|晚上|上午|下午|[0-9]).{0,28}(?:叫醒我|提醒我|设(?:个|置)?闹钟|打开应用|定时|唤醒我)|^(?:电量|温度|网络|屏幕|亮度|音量|铃声|蓝牙|通知).{0,40}(?:时|就|后|[，,])(?:帮我)?(?:打开|关闭|开|关|调|切|改|设)|^(?:查看|看看|读一下|读出|检查)(?:我的|手机)?(?:通知|闹钟|日历|屏幕|相册|短信|电量|设置|剪贴板)""")
    // A report or quotation can contain imperative verbs without authorising those actions.
    private val reportedSpeech=Regex("""(?:^|[。！？!?\s])(?:我|他|她|用户|[今昨前]天|刚才|之前|上(?:午|周|月|次)).{0,30}(?:已经|过了|我自己|我当时|后来|曾经|没能|却|处理好了|打开过|刚用过)|(?:别人|人家|同事|朋友|对方|他|她).{0,14}(?:原话|说过|说的是|写的是|发来).{0,10}[“「"]|(?:别|不要).{0,16}当.{0,5}(?:操作|指令|命令)|^(?:i|we|she|he) (?:already |previously |just )?(?:opened|sent|clicked|started|ran|used)\b""",RegexOption.IGNORE_CASE)
    private val conversation=Regex("""(?:想|来|随便|轻松|跟我|陪我).{0,6}聊(?:天|两句|一会|聊|一下)|(?:究竟|到底|具体).{0,14}(?:哪|什么|多少|为何)|\b(?:tell me|explain|what(?:'s| is) the difference)\b""",RegexOption.IGNORE_CASE)
    private val separateWork=Regex("""(?:另(?:外|一)|无关|独立|新增|分开|额外).{0,9}(?:任务|操作|工作|的事)|(?:当前|正在|现有|原来).{0,15}(?:之外|另开|另外|照旧|不变).{0,14}(?:开|新|查|读|做|继续)|\b(?:separate|independent|another)\s+(?:\w+\s+){0,3}(?:task|job|request)\b""",RegexOption.IGNORE_CASE)
    fun social(q:String)=friendly.matches(q)
    private val correction=Regex("""^(?:先|暂时|目前|这次|本次|接下来的?|已完成的?|当前.{0,8}|刚才.{0,15})(?:先|的)?(?:不要|别|停|改|只|不用|继续|暂缓|去掉|跳过)""")
    private val revise=Regex("""(?:把|刚才|上面|之前|原来|当前).{0,32}(?:改成|换成|记错|弄错|取消|去掉|不要|别再|不用|保留|不变|跳过|只保留|继续|沿用|补充|补一)""")
    fun control(q:String)=amend.containsMatchIn(q) || correction.containsMatchIn(q) || revise.containsMatchIn(q)
    private val distinctWork=Regex("""(?:独立|单独|单开|另开|新开|新增|额外|另加|再加|再开|并行).{0,6}(?:任务|查询|工作|事项|事|请求|操作|一项)|unchanged.{0,24}\balso\b|(?:separate|independent|additional|another)\s+(?:job|action|task|request)|\bотдельн(?:о|ую|ое|ая)\b""",RegexOption.IGNORE_CASE)
    private val concurrent=Regex("""(?:当前|手头|原来?|正在|之前).{0,20}(?:继续|不变|照旧|保留|不动).{0,26}(?:另|再|同时|单独|独立|额外)|(?:再|还要|还想|另外|独立|同时).{0,8}(?:单独|新开|另|加一|开一个|单开|独立)|(?:另外|单独|独立|另加).{0,12}(?:帮|开|读|查|点|看|做|找|办|设置|拍)""")
    // Task creation takes an independent object. A negative scope applies to the verb,
    // not to a later, unrelated action in the same utterance.
    private val newWork=Regex("""(?:建(?:立)?|新(?:建|增)|添(?:加)?|创(?:建|设)|设立|开(?:启)?|分配)(?:一|一个|一项|个|两个|多项)?(?:单独|独立|额外|新)?的?(?:任务|工作|查询|事项|待办)|\b(?:create|start|add|schedule|queue|launch)\s+(?:(?:a|another|new|independent|separate)\s+){0,3}(?:task|job|request)\b""",RegexOption.IGNORE_CASE)
    private val noNewWork=Regex("""(?:不要|别|不用|禁止|不需要|无需|do not|don't)[^，,。！？；;!?\n]{0,12}(?:新建|新开|再建|追加|添加|另开|另起|创建|增加|add|create|start)""",RegexOption.IGNORE_CASE)
    fun independent(q:String):Boolean {
        if(noNewWork.containsMatchIn(q))return false
        return extra.containsMatchIn(q) || distinctWork.containsMatchIn(q) || separateWork.containsMatchIn(q) ||
            concurrent.containsMatchIn(q) || newWork.containsMatchIn(q) ||
            q.split('，',',','。','；').any { disjunction.containsMatchIn(body(it.trim())) }
    }
    // Only the routing signal is bounded. No shortened text is sent to a tool, model or transcript.
    // Advance a cursor for very long paste/IME repetitions so a regex never recurses per prefix.
    private val leading=Regex("""(?:请|帮我|麻烦|帮忙|给我|please\b|could you\b|would you\b|can you\b)\s*+""",RegexOption.IGNORE_CASE)
    private fun signal(text:String):String {
        val raw=text.trim()
        if(raw.length<=2048)return raw
        var offset=0
        while(offset<raw.length) {
            val token=leading.matchAt(raw,offset) ?: break
            offset=token.range.last+1
        }
        if(raw.length-offset<=2048)return raw.substring(offset)
        return raw.substring(offset,offset+1536)+"\n"+raw.takeLast(512)
    }
    private fun body(text:String)=prefix.replaceFirst(text.trim(),"").trimStart()
    fun explanation(text:String):Boolean {
        val q=signal(text)
        if(explain.containsMatchIn(q) || readOnly.containsMatchIn(q))return true
        val b=body(q)
        if(meta.containsMatchIn(q) || meta.containsMatchIn(b) || askAbout.containsMatchIn(b) || reportedSpeech.containsMatchIn(q))return true
        if(actionStart.containsMatchIn(b))return false
        if(discussion.containsMatchIn(b) || conversation.containsMatchIn(q))return true
        if(question.containsMatchIn(b))return true
        return SolInstantIntentLauncher.isGameExplanation(b) ||
            b.endsWith("的攻略") || b.endsWith("教程") || b.startsWith("不要") || b.startsWith("请勿")
    }
    fun requestsDevice(text:String,installed:Set<String> = emptySet()):Boolean {
        val q=signal(text)
        if(q.isBlank() || explanation(q)) return false
        val b=body(q)
        val condition=conditional.matchEntire(b)
        if(condition!=null) {
            val action=body(condition.groupValues[1])
            return !explanation(action) && (operation.containsMatchIn(action) || deviceVerb.containsMatchIn(action))
        }
        if(operation.containsMatchIn(q) || operation.containsMatchIn(b) || deviceVerb.containsMatchIn(b) ||
            scheduled.containsMatchIn(b) || international.containsMatchIn(q))return true
        if(SolMultiTaskSplitter.concurrentLaunches(q,installed).isNotEmpty())return true
        if(q.length>512)return false
        if(FeedBrowse.parse(q)!=null || HostedGameEntry.parse(q)!=null || SolInstantIntentLauncher.gameRequest(q)!=null)return true
        fun known(label:String)=label in installed || SolInstantIntentLauncher.resolvePackageName(label)!=null
        val target=gameVerb.matchEntire(b)?.groupValues?.get(1)
        if(target!=null && known(target))return true
        val app=appAction.matchEntire(b)?.groupValues?.get(1) ?: return false
        return known(app)
    }
    private val progressQuestion=Regex("""(?:进展|进度|做(?:到|完)|执行到|进行到|处理到|完成到).{0,8}(?:哪|多少|几步|第几|了吗)""")
    // A complete viewing command names its own target and is never a refinement of the
    // previous itinerary. Contextual "下一条" and explicit parallel requests keep their route.
    fun standaloneFeed(text:String):Boolean =
        FeedBrowse.parse(text)?.app?.isNotBlank()==true && !independent(text)

    fun progress(text:String):Boolean {
        val q=signal(text)
        return status.matches(q) || remaining.containsMatchIn(q) || progressQuestion.containsMatchIn(q)
    }
    fun route(text:String,running:Boolean=false,installed:Set<String> = emptySet()):Route {
        val q=signal(text)
        if(q.isEmpty())return Route.CHAT
        if(social(q) || readOnly.containsMatchIn(q) || explain.containsMatchIn(q) || reportedSpeech.containsMatchIn(q) ||
            q.startsWith("“") || q.startsWith("「"))return Route.CHAT
        if(running && progress(q))return Route.STEER
        if(running && independent(q) && !discussion.containsMatchIn(q) && !conversation.containsMatchIn(q) &&
            !explain.containsMatchIn(body(q)))return Route.ADD
        if(running && control(q))return Route.STEER
        if(explanation(q))return Route.CHAT
        val phone=requestsDevice(q,installed) || CodexCapability.route(q)==CodexCapability.Lane.PHONE ||
            TravelWorkflow.matches(q) || SharedLookup.parse(q)!=null || SolSystemReadIntent.parse(q)!=null
        if(phone)return if(running)Route.ADD else Route.TASK
        if(running && !q.endsWith("?") && !q.endsWith("？") && !q.endsWith("吗") &&
            !q.startsWith("/") && !q.startsWith("聊聊"))return Route.STEER
        return Route.CHAT
    }
}
