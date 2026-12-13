package ai.sol.next.core.agent

import ai.sol.next.core.graph.OsDriverPort
import ai.sol.next.core.graph.SolInstantIntentLauncher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Finds an explicitly requested game inside its host without replacing the user's game objective. */
object HostedGameEntry {
    data class Request(val host:String, val packageName:String, val game:String, val goal:String)
    data class Result(val note:String, val actions:Int, val entered:Boolean)
    private val prefix=Regex("""^(?:(?:你|请|帮我|给我|麻烦|帮忙|现在|直接|先|去)\s*+){0,8}(?:(?:打开|启动|进入|用|在)\s*)?微信(?:里|上|中|的)?\s*(?:[，,、]\s*|然后\s*|接着\s*|再\s*|帮我\s*|给我\s*+){0,8}""")
    private val play=Regex("""^(?:打开|进入|玩|打|来)(?:一|两|二|三|四|五|六|七|八|九|十|[0-9]+)?(?:局|把|次)?\s*(?:小游戏|小程序游戏)?\s*(.+)$""")
    private val exclusions=Regex("""^(?:如何|怎么|怎样|解释|教我|不要|别|请勿|不用)|不要操作|不要执行|只解释""")
    fun parse(goal:String):Request? {
        val clean=goal.trim()
        if(clean.length !in 5..300 || exclusions.containsMatchIn(clean))return null
        val start=prefix.find(clean) ?: return null
        val tail=clean.substring(start.value.length)
        val match=play.matchEntire(tail) ?: return null
        val name=match.groupValues[1].split(Regex("""[，,。；;!！?？\n]|然后|接着|并且|并完成|直到|帮我|给我""")).first()
            .trim().removeSuffix("小游戏").removeSuffix("小程序").trim().trim('「','」','《','》','“','”','"').trim()
        val namedPlay=tail.startsWith("玩") || Regex("""^(?:打|来)(?:一|两|二|三|四|五|六|七|八|九|十|[0-9]+)(?:局|把)""").containsMatchIn(tail)
        if(name.length !in 2..30 || name in setOf("游戏","小游戏","小程序","一把","一局") ||
            !(namedPlay || SolInstantIntentLauncher.exactApp(name)?.let {UiSnapshot.isGamePackage(it.pkg)}==true ||
                tail.contains("小游戏") || tail.contains("小程序游戏")))return null
        if(Regex("""(?:登录|充值|支付|转账|发送|消息|搜索|购买|下载|安装|退出|返回)""").containsMatchIn(name))return null
        return Request("微信","com.tencent.mm",name,clean)
    }
    private fun labels(s:UiSnapshot)=s.elements.filter {it.enabled && it.bounds.isValid}.map {it.label.trim()}
    private fun container(s:UiSnapshot)=s.activity.contains("AppBrand",true) ||
        s.gameSurfaceKind==UiSnapshot.GameSurfaceKind.MINI_PROGRAM_GAME
    private fun library(s:UiSnapshot):Boolean {
        val text=labels(s)
        return s.activity.contains("AppBrandLauncher",true) || text.any {it in setOf("我的小程序","最近使用的小程序","搜索小程序")} ||
            (s.elements.any {it.label.trim()=="小程序" && it.bounds.centerY<180} &&
                text.any {it in setOf("最近使用","添加的小程序")}) ||
            (s.activity.contains("Search",true) && s.elements.any {it.label.trim()=="小程序" && it.selected && it.bounds.centerY<350})
    }
    private fun blocked(s:UiSnapshot)=s.elements.any {it.enabled && (it.role.contains("dialog",true) ||
        it.className.contains("dialog",true) || Regex("""登录后|请登录|验证码|允许访问|隐私政策|使用协议|网络异常|加载失败""").containsMatchIn(it.label))}
    private fun native(s:UiSnapshot,name:String)=s.elements.singleOrNull {
        it.enabled && it.clickable && !it.editable && !it.fromOcr && it.id>0 && it.bounds.isValid && it.label.trim().equals(name,true)
    }
    internal fun titles(request:Request):List<String> {
        val known=SolInstantIntentLauncher.exactApp(request.game)
        return buildList {
            add(request.game)
            known?.let {
                add(it.canonical)
                if(it.pkg.startsWith("com.tencent.") || it.pkg.startsWith("com.qqgame."))add("腾讯"+it.canonical)
            }
        }.distinct()
    }
    private fun gameTile(request:Request,s:UiSnapshot):UiElement? {
        for(name in titles(request)) {
            val matches=s.elements.filter {it.enabled && !it.editable && it.label.trim().equals(name,true) && it.bounds.isValid}
            if(matches.isNotEmpty())return if(matches.size==1)native(s,name) else null
        }
        return null
    }
    internal fun target(request:Request,s:UiSnapshot):UiElement? {
        if(s.pkg!=request.packageName || blocked(s) || container(s) && !library(s))return null
        if(library(s))return gameTile(request,s)
        val tabs=s.elements.filter {it.bounds.centerY>830 && it.enabled}.map {it.label.trim()}.toSet()
        val main=setOf("微信","通讯录","发现","我").all {it in tabs}
        if(!main)return null
        val discover=s.elements.any {it.label.trim()=="发现" && it.selected && it.bounds.centerY>830} ||
            labels(s).count {it in setOf("朋友圈","扫一扫","摇一摇","看一看","搜一搜","附近","小程序") }>=2
        return if(discover)native(s,"小程序") else native(s,"发现")
    }

    /** At most one action per observed page. Existing game state is handed to the normal game agent. */
    suspend fun prepare(request:Request,driver:OsDriverPort,gate:suspend()->Boolean={true},
                        progress:suspend(String)->Unit={}):Result {
        var actions=0
        var searched=false
        val visited=mutableSetOf<String>()
        var pinned:UiSnapshot?=null
        fun end(detail:String,entered:Boolean=false)=Result("微信小游戏入口核对。$detail\n完整目标仍为「${request.goal}」。进入小游戏仅完成入口，继续执行剩余对局目标，核验结算画面后再汇报。",actions,entered)
        suspend fun read():UiSnapshot? {
            currentCoroutineContext().ensureActive()
            if(!gate() || driver.currentForegroundPackage()!=request.packageName)return null
            val s=driver.captureControlPage() ?: return null
            if(s.pkg!=request.packageName || driver.currentForegroundPackage()!=request.packageName || !gate())return null
            val original=pinned
            if(original!=null && (s.displayId!=original.displayId || s.widthPx!=original.widthPx || s.heightPx!=original.heightPx))return null
            pinned=s
            return s
        }
        if(!driver.isConnected())return end("驱动尚未连接，入口未操作。")
        var frame=read() ?: return end("当前宿主或屏幕未核验，请先确认目标画面。")
        repeat(4) {
            if(blocked(frame))return end("当前有弹窗，需要先处理当前弹窗。")
            if(container(frame) && !library(frame)) {
                val named=labels(frame).any {label->titles(request).any {label.equals(it,true)}}
                return end(if(named)"已在「${request.game}」容器，沿用当前进度，不重新打开微信。"
                    else "已在小程序容器，先核对是不是「${request.game}」。保留当前画面，避免重新打开宿主或退出对局。",named)
            }
            // The first launch snapshot can be the splash or a half-populated native tree.
            // Wait only while no actionable host surface exists. Never replay a previous click.
            if(actions==0 && !library(frame) && target(request,frame)==null) {
                for(attempt in 1..6) {
                    driver.awaitForegroundChange(65L)
                    val loaded=read() ?: return end("页面已变化，保留当前进度。")
                    if(blocked(loaded))return end("当前有弹窗，请先处理。")
                    frame=loaded
                    if(container(frame) && !library(frame))return end("已进入小程序，先核对当前游戏与对局。",labels(frame).any { it in titles(request) })
                    if(library(frame) || target(request,frame)!=null)break
                }
            }
            var chosen=target(request,frame)
            if(chosen==null && library(frame) && !searched) {
                searched=true
                progress("正在微信小程序内查找「${request.game}」")
                val found=VerifiedSearch.run(frame,request.game,driver,gate={
                    gate() && driver.currentForegroundPackage()==request.packageName
                },screenAllowed={library(it) && !blocked(it)})
                if(found.started)actions++
                // Exact mini-app titles may have no surrounding description. Check the selected
                // mini-app search scope and the query readback before accepting that result.
                val observed=if(found.frame==null && found.started)read() else null
                val sameQuery=observed?.elements?.any {it.editable && (it.value==request.game || it.label==request.game)}==true
                val exact=observed?.takeIf {sameQuery && !it.imeVisible && library(it) && target(request,it)!=null}
                val result=found.frame ?: exact
                if(result==null)return end("小程序搜索${if(found.submitted)"已提交" else if(found.started)"已开始" else "入口待核对"}。${found.reason} 请从当前搜索状态继续，不重复打开微信或重新提交相同搜索。")
                if(result.pkg!=request.packageName || result.displayId!=frame.displayId || !library(result))
                    return end("搜索后的分类或屏幕需要核对，只选择小游戏结果，保留当前搜索。")
                frame=result
                chosen=target(request,frame)
            }
            val next=chosen ?: return end(if(library(frame))
                "已到小程序列表，未找到唯一同名「${request.game}」入口。使用此页的小程序搜索查找准确名称，并核对结果类型。不要重新开微信或转去独立游戏 App。"
                else "保留当前微信页面。先识别所在页面，再沿最短路径进入小程序，优先使用当前可见的同名最近使用入口。")
            val stamp=next.label.trim()+"|"+frame.activity+"|"+frame.elements.map {it.label.trim()}.sorted().joinToString("|")
            if(!visited.add(stamp))return end("已经操作过当前「${next.label}」入口，尚无新结果，先观察加载状态，不重复点击。")
            // Insets and orientation can settle between the first two captures. Reacquire the
            // same unique item on this page and require stable bounds before one dispatch.
            var fresh=read() ?: return end("屏幕或任务已变化，入口操作停止。")
            var actual=target(request,fresh)
            if(actual!=null && actual.label==next.label && actual.resourceId==next.resourceId &&
                actual.bounds!=next.bounds && actual.bounds.centerDistanceTo(next.bounds)<=52 &&
                (frame.activity.isBlank() || frame.activity==fresh.activity)) {
                val moved=actual
                driver.awaitForegroundChange(55L)
                val stable=read() ?: return end("屏幕或任务已变化，入口操作停止。")
                actual=target(request,stable)?.takeIf { it.bounds==moved.bounds && it.resourceId==moved.resourceId &&
                    it.label==moved.label && stable.activity==fresh.activity }
                fresh=stable
            } else if(actual?.bounds!=next.bounds) actual=null
            if(actual==null || actual.label!=next.label || actual.resourceId!=next.resourceId)
                return end("入口位置已变化，使用当前画面重新核对。")
            if(!gate())return end("任务已变更。")
            progress("正在打开微信内的「${actual.label}」")
            val result=driver.groundedClick(id=actual.id)
            actions++
            if(!result.ok)return end("「${actual.label}」的点击回执未确认，先核对当前画面。")
            val before=fresh
            var changed:UiSnapshot?=null
            repeat(10) {
                if(changed==null) {
                    driver.awaitForegroundChange(80L)
                    val after=read() ?: return end("屏幕或任务已变化，保留此前操作。")
                    if(after.activity!=before.activity || labels(after).toSet()!=labels(before).toSet())changed=after
                }
            }
            frame=changed ?: return end("已点「${actual.label}」，仍等待页面变化。下一步先观察，不重复打开这个入口。")
        }
        return end("已完成可核验的入口步骤，请从当前页面继续。")
    }
}
