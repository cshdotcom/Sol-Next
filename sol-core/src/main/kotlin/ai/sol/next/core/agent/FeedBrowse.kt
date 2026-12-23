package ai.sol.next.core.agent

import ai.sol.next.core.graph.OsDriverPort
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

/** Bounded, read-only feed navigation. Time on a card is counted only when explicitly requested. */
object FeedBrowse {
    data class Request(val app:String,val count:Int,val defaultCount:Boolean=false,val secondsPerItem:Int?=null)
    private const val apps="抖音极速版|快手极速版|抖音|快手|TikTok"
    private const val number="[0-9一二两三四五六七八九十百]+"
    private const val verb="(?:刷(?:一下|一刷)?|浏览|看看|看)"
    private const val countGroup="($number)(?:条|个)"
    private const val video="(?:短视频|视频)?"
    private const val modifier="(?:(?:随机|随便|随手|随意|连续|快速|直接|正常|往下|向下|往上|向上){1,3})?"
    private val courtesy=Regex("""^(?:请你|请|你)?(?:帮我|给我|替我|帮忙)?(?:先)?""")
    private val launch=Regex("""^(?:打开|开启|启动|进入|点开)($apps)(?:App|软件)?(?:[，,。；;、]+)?(?:然后|接着|之后|再|并且|并)?(.+)$""", RegexOption.IGNORE_CASE)
    private val before=Regex("""^$modifier(?:在|用)?($apps)(?:里|上|中)?$modifier$verb(?:$countGroup)?$video$""", RegexOption.IGNORE_CASE)
    private val after=Regex("""^$modifier$verb(?:$countGroup)?($apps)$video$""",RegexOption.IGNORE_CASE)
    private val postfix=Regex("""^$modifier$verb($apps)$countGroup$video$""",RegexOption.IGNORE_CASE)
    private val next=Regex("""^(?:在|用)?($apps)?(?:里|上)?(?:切换到|切到|切换|看)?下一条(?:视频)?$""",RegexOption.IGNORE_CASE)
    private val inApp=Regex("""^$modifier$verb(?:$countGroup)?$video$""")
    // Unknown apps must explicitly request a short-video feed and then prove the surface.
    private val namedFeed=Regex("""^(?:进入|打开|启动|用|在)([\p{L}\d._-]{2,28}?)(?:里|中|上)?[，,。；;、]?(?:然后|接着|再|并)?$modifier$verb$countGroup(?:短视频|视频流)$""")
    private val spaces=Regex("""\s+""")
    private val dwellSuffix=Regex("""[，,。；;、]?(?:每(?:一)?(?:个|条)(?:短?视频)?|每个?短?视频)(?:都)?(?:刷|看|播放|停留|观看)?($number)秒(?:钟)?$""")
    private val supported=setOf("com.ss.android.ugc.aweme","com.ss.android.ugc.aweme.lite",
        "com.smile.gifmaker","com.kuaishou.nebula","com.zhiliaoapp.musically","com.ss.android.ugc.trill")
    fun parse(text:String):Request? {
        if(text.length !in 1..160) return null
        val clean=courtesy.replaceFirst(text.trim().replace(spaces,"").trimEnd('。','！','!','吧','，',','),"")
        val dwell=dwellSuffix.find(clean) ?: return parseAction(clean)
        val seconds=count(dwell.groupValues[1])?.takeIf { it in 1..600 } ?: return null
        val action=clean.substring(0,dwell.range.first)
        // "下一条" is a navigation instruction, not a request to time the current card.
        if ("下一条" in action) return null
        return parseAction(action)?.copy(secondsPerItem=seconds)
    }
    private fun parseAction(s:String):Request? {
        namedFeed.matchEntire(s)?.let { m->
            val name=m.groupValues[1]
            if(name.none { it in "，,。；;" } && !name.contains("然后") && !name.contains("搜索"))
                return count(m.groupValues[2])?.let { Request(name,it) }
        }
        val opened=launch.matchEntire(s)
        val host=opened?.groupValues?.get(1).orEmpty()
        val action=opened?.let { courtesy.replaceFirst(it.groupValues[2],"") } ?: s
        // "随机" describes the recommendations. Never randomize the axis or swallow additional actions.
        fun request(app:String,raw:String):Request? {
            if(host.isNotBlank() && app.isNotBlank() && !host.equals(app,true))return null
            val name=host.ifBlank { app }
            if(raw.isEmpty())return Request(name,3,true)
            return count(raw)?.let { Request(name,it) }
        }
        next.matchEntire(action)?.let { return request(it.groupValues[1],"1") }
        for (pattern in listOf(before,postfix)) pattern.matchEntire(action)?.let {
            return request(it.groupValues[1],it.groupValues[2])
        }
        after.matchEntire(action)?.let { return request(it.groupValues[2],it.groupValues[1]) }
        if(host.isNotEmpty()) inApp.matchEntire(action)?.let { return request(host,it.groupValues[1]) }
        return null
    }
    private fun count(raw:String):Int? {
        raw.toIntOrNull()?.let { return it.takeIf { n->n in 1..10000 } }
        val digits=mapOf('一' to 1,'二' to 2,'两' to 2,'三' to 3,'四' to 4,'五' to 5,'六' to 6,'七' to 7,'八' to 8,'九' to 9)
        if(raw.length==1) return digits[raw[0]] ?: when(raw) { "十"->10; "百"->100;else->null }
        var value=0;var pending=0
        for(c in raw) when {
            c in digits -> { if(pending!=0)return null;pending=digits.getValue(c) }
            c=='十' -> { value+=(if(pending==0)1 else pending)*10;pending=0 }
            c=='百' -> { if(pending==0 || value>0)return null;value=pending*100;pending=0 }
            else -> return null
        }
        return (value+pending).takeIf { it in 1..999 }
    }
    private val authorId=Regex("author|nickname|user_name|username|creator|account_name",RegexOption.IGNORE_CASE)
    private val captionId=Regex("desc|caption|video_title|content_desc|video_content",RegexOption.IGNORE_CASE)
    private val changingId=Regex("subtitle|lyric|transcript|clock|progress|like_count|comment_count|play_count|time_text",RegexOption.IGNORE_CASE)
    private val clockText=Regex("""(?<![0-9])(?:[0-2]?[0-9])[:：][0-5][0-9](?:[:：][0-5][0-9])?(?![0-9])""")
    private val chrome=Regex("^(?:首页|朋友|推荐|同城|关注|精选|我|消息|直播|搜索|分享|转发|收藏|评论|点赞|不感兴趣|播放|暂停|加载中|正在加载|loading|home|following|for you|search|share|comment|like)$",RegexOption.IGNORE_CASE)
    private val counter=Regex("^(?:[0-9.,]+[万亿wkmb]?|[0-9:：/]+|.*(?:点赞|评论|粉丝|播放|人在线|分钟前|小时前|秒前|秒后|刚刚).*)$",RegexOption.IGNORE_CASE)
    private val blocker=Regex("登录后|请登录|验证码|滑块验证|网络异常|加载失败|青少年模式|隐私政策|允许访问|更新应用|立即更新|sign in|captcha",RegexOption.IGNORE_CASE)
    internal fun identity(s:UiSnapshot):Set<String> {
        fun clean(value:String)=clockText.replace(value,"").trim().replace(Regex("\\s+")," ")
        val nodes=s.elements.filter { it.enabled && !it.editable && it.bounds.isValid && !changingId.containsMatchIn(it.resourceId) }
        val authors=nodes.filter { authorId.containsMatchIn(it.resourceId) || it.label.trim().startsWith("@") }
            .map { "a:"+clean(it.label) }.filter { it.length>3 }.toSet()
        val captions=nodes.filter { captionId.containsMatchIn(it.resourceId) }.map { clean(it.label) }
            .filter { it.length>=4 && !counter.matches(it) && !chrome.matches(it) }.map { "c:$it" }.toSet()
        if(authors.isNotEmpty() && captions.isNotEmpty()) return authors+captions
        // OCR has no resource IDs. Require an author marker and a stable lower-page caption.
        if(authors.isEmpty()) return emptySet()
        val authorBottom=nodes.filter { it.label.trim().startsWith("@") }.minOfOrNull { it.bounds.bottom } ?: return emptySet()
        val lower=nodes.filter { it.bounds.centerY in maxOf(650,authorBottom-20)..875 && it.bounds.centerX<820 }
            .map { clean(it.label) }.filter { it.length>=6 && !it.startsWith("@") && !counter.matches(it) &&
                !chrome.matches(it) && !blocker.containsMatchIn(it) }
        return if(lower.isEmpty()) emptySet() else authors+lower.map { "c:$it" }
    }
    // OCR can omit the author on one frame. For timed viewing only, accept one stable
    // lower caption with a full action rail. Never count a change in counters or author.
    private fun timedKey(s:UiSnapshot):Set<String> {
        val normal=identity(s)
        if(s.elements.any { it.editable } || normal.count { it.startsWith("a:") }>1) return normal
        val actions=s.elements.asSequence().filter { it.enabled && it.bounds.isValid &&
            it.bounds.centerX>=760 && it.bounds.centerY in 180..900 }
            .map { it.label.trim().lowercase() }.filter { feedChrome.matches(it) }.distinct().take(3).count()
        if(actions<3) return normal
        val caption=s.elements.asSequence().filter { it.enabled && it.bounds.isValid &&
            it.bounds.centerY in 650..875 && it.bounds.centerX<760 && it.bounds.left<250 &&
            !changingId.containsMatchIn(it.resourceId) && !authorId.containsMatchIn(it.resourceId) }
            .map { it.label.trim() }.filter { it.length>=8 && !it.startsWith("@") && !counter.matches(it) &&
                !clockText.containsMatchIn(it) && !chrome.matches(it) && !blocker.containsMatchIn(it) }
            .distinct().singleOrNull() ?: return normal
        if(normal.isNotEmpty() && normal.filter { it.startsWith("c:") }!=listOf("c:$caption")) return normal
        return setOf("c:$caption")
    }
    private val drawerItem=Regex("^(?:我的钱包|我的订单|我的收藏|观看历史|我的客服|我的小程序|创作者中心|设置与隐私|钱包|扫一扫|设置|订单|我的足迹|观看记录|历史记录|小程序|更多功能)$")
    private val drawerPanel=Regex("""(?:side_?bar|drawer|side_?menu)(?:_?(?:panel|content|menu|list|container|root))?$""",RegexOption.IGNORE_CASE)
    private fun blocked(s:UiSnapshot):Boolean {
        if(s.imeVisible || s.focusedInput!=null)return true
        val menu=mutableSetOf<String>()
        for(e in s.elements) {
            if(!e.bounds.isValid)continue
            if(e.editable && e.focused || e.role.contains("dialog",true) || e.className.contains("dialog",true) ||
                blocker.containsMatchIn(e.label))return true
            if(e.bounds.width in 240..955 && e.bounds.height>=450 &&
                drawerPanel.containsMatchIn(e.resourceId.substringAfterLast('/')))return true
            val label=e.label.trim()
            if(drawerItem.matches(label) && menu.add(label) && menu.size>=2)return true
        }
        return false
    }

    // Normalized content coordinates. A fixed x avoids Android edge gestures and horizontal pagers.
    internal val nextVideo = ai.sol.next.core.graph.MultiTouchTrack(480,700,480,245,endMs=195L)

    private val feedChrome=Regex("""赞|点赞|评论|转发|分享|收藏|like|comment|share|save""",RegexOption.IGNORE_CASE)
    private fun surface(s:UiSnapshot):Boolean {
        if(s.pkg in supported)return true
        val cues=s.elements.asSequence().filter { it.enabled && it.bounds.centerX>=760 && it.bounds.centerY in 180..900 }
            .mapNotNull { feedChrome.find(it.label)?.value }.distinct().take(2).count()
        return cues==2 && s.elements.none { it.editable }
    }
    fun isVideoCard(s:UiSnapshot)=!blocked(s) && surface(s) && identity(s).isNotEmpty()
    suspend fun run(request:Request,driver:OsDriverPort,pkg:String,display:Int?,
                    gate:suspend ()->Boolean,onProgress:(String)->Unit):LocalScreenAgent.Outcome {
        var completed=0
        var pinned=display
        val seconds=request.secondsPerItem
        val defaultNote=if(request.defaultCount) "未指定数量，默认核验 3 条。\n" else ""
        fun finish(ok:Boolean,message:String)=LocalScreenAgent.Outcome(ok,defaultNote+message,completed)
        if(pkg.isBlank() || pkg !in supported && (request.app.isBlank() || pkg.startsWith("ai.sol.next") || SolSensitiveGuard.isFinancePackageOrName(pkg)) || request.count !in 1..10000 || seconds!=null && seconds !in 1..600 || !driver.isConnected())
            return finish(false,"当前应用不支持本地短视频浏览。")
        suspend fun capture(visual:Boolean):UiSnapshot? {
            currentCoroutineContext().ensureActive()
            if(!gate() || driver.currentForegroundPackage()!=pkg) return null
            val s=(if(visual)driver.captureGroundedSnapshot(true,false) else driver.captureControlPage()) ?: return null
            if(s.pkg!=pkg || pinned!=null && s.displayId!=pinned || driver.currentForegroundPackage()!=pkg || !gate()) return null
            pinned=s.displayId
            return s
        }
        fun cardKey(s:UiSnapshot)=if(seconds==null) identity(s) else timedKey(s)
        suspend fun observe():UiSnapshot? {
            val native=capture(false) ?: return null
            if(blocked(native)) return native
            return if(cardKey(native).isNotEmpty()) native else capture(true) ?: native
        }
        suspend fun waitForItem(previous:UiSnapshot?,seen:Set<Set<String>>):UiSnapshot? {
            // Pagers may expose both the departing card and the new one for a frame.
            val captions=previous?.let(::cardKey).orEmpty().filter { it.startsWith("c:") }
            var pending:Set<String>?=null
            var observedAt=0L
            repeat(48) { attempt->
                if(attempt>0) {
                    driver.awaitForegroundChange(if(pending==null) 55L else 32L)
                    // Accessibility events may be queued faster than frames. Never spend the
                    // entire polling budget reading the same frame in a tight loop.
                    val elapsedMs=(System.nanoTime()-observedAt)/1_000_000L
                    if(elapsedMs<24L)kotlinx.coroutines.delay(24L-elapsedMs)
                }
                observedAt=System.nanoTime()
                if(previous!=null && pending==null && attempt%3==0 && gate())
                    driver.refreshObservedPage(previous)
                val s=observe() ?: return null
                if(blocked(s))return null
                if(previous!=null && (s.widthPx!=previous.widthPx || s.heightPx!=previous.heightPx ||
                    s.activity.isNotBlank() && previous.activity.isNotBlank() && s.activity!=previous.activity))return null
                val key=cardKey(s)
                if(!surface(s) || key.isEmpty() || key in seen || key.any { it in captions }) {
                    pending=null
                } else if(key==pending || previous==null && key.any { it.startsWith("a:") }) {
                    return s
                } else pending=key
            }
            return null
        }
        var frame=withTimeoutOrNull(3000L){waitForItem(null,emptySet())}
            ?: return finish(false,"未确认推荐视频，可能仍在加载、侧栏、弹窗或输入界面。未滑动。")
        val seen=mutableSetOf(cardKey(frame))
        repeat(request.count) { index ->
            // Timed viewing includes the first confirmed card. Re-read after a cancellable
            // sleep, using the fresh surface handle for the next swipe. No per-frame polling.
            if(seconds!=null) {
                val key=cardKey(frame)
                onProgress("第 ${index+1}/${request.count} 条 · 停留 $seconds 秒")
                kotlinx.coroutines.delay(seconds*1000L)
                if(!gate() || driver.currentForegroundPackage()!=pkg) return finish(false,"任务或应用已切换，已核验 $completed 条。")
                driver.refreshObservedPage(frame)
                val end=observe()
                if(end==null || blocked(end) || !surface(end) || cardKey(end)!=key ||
                    end.widthPx!=frame.widthPx || end.heightPx!=frame.heightPx || end.activity!=frame.activity)
                    return finish(false,"未确认停留期间仍为同一条视频，已停止。已核验 $completed 条。")
                frame=end
                completed++
                if(completed==request.count) return finish(true,"已核验 $completed 条短视频，每条停留 $seconds 秒。")
            }
            currentCoroutineContext().ensureActive()
            if(!gate() || driver.currentForegroundPackage()!=pkg) return finish(false,"任务已暂停或页面变化。")
            val result=driver.advanceFeed(frame,nextVideo)
            if(!result.ok)return finish(false,"未确认上滑结果，已核验 $completed 条。")
            val fresh=withTimeoutOrNull(2500L) { waitForItem(frame,seen) }
                ?: return finish(false,"未确认下一条视频，已停止滑动。已核验 $completed 条。")
            if(!gate())return finish(false,"任务已切换，当前结果待核验。")
            frame=fresh
            seen+=cardKey(frame)
            if(seconds==null) {
                completed++
                onProgress("已切换并核验 $completed/${request.count} 条")
            }
        }
        return finish(true,"已切换并核验 $completed 条短视频内容。")
    }
}
