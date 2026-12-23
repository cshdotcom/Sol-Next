package ai.sol.next.core.agent

import ai.sol.next.core.graph.OsDriverPort
import ai.sol.next.core.graph.MultiTouchTrack
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.launch
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class FeedBrowseTest {
    private val pkg="com.ss.android.ugc.aweme"
    private fun frame(caption:String="第一段内容",epoch:Long=1,display:Int=7)=UiSnapshot(epoch,display,pkg=pkg,
        frameDHash=epoch.toString(),elements=listOf(
            UiElement(1,"text","@旅行作者",resourceId="author",bounds=UiBounds(20,630,420,680)),
            UiElement(2,"text",caption,resourceId="video_desc",bounds=UiBounds(20,690,780,800)),
            UiElement(3,"text",epoch.toString(),resourceId="like_count",bounds=UiBounds(900,450,990,500))))
    private inner class Port(val frames:List<UiSnapshot>):OsDriverPort {
        var foreground=pkg
        var reads=0;var scrolls=0;var visualReads=0
        override fun isConnected()=true
        override fun currentForegroundPackage()=foreground
        override fun readUiGraphSummary()=""
        override suspend fun tap(xNorm:Int,yNorm:Int)=""
        override suspend fun swipe(x1:Int,y1:Int,x2:Int,y2:Int,durationMs:Long)=""
        override suspend fun openApp(query:String)=""
        override suspend fun globalAction(action:String)=""
        override suspend fun captureGroundedSnapshot(includeAnnotatedImage:Boolean,encodeImage:Boolean):UiSnapshot {
            if(includeAnnotatedImage)visualReads++
            return frames[(reads++).coerceAtMost(frames.lastIndex)]
        }
        override suspend fun groundedScroll(direction:String,id:Int?,findText:String?,maxPages:Int):GroundedActionResult =
            error("A horizontal pager can claim an unqualified node scroll")
        override suspend fun advanceFeed(frame:UiSnapshot,track:MultiTouchTrack):GroundedActionResult {
            assertEquals(pkg,frame.pkg)
            assertEquals(7,frame.displayId)
            assertEquals(track.x1,track.x2)
            assertTrue(track.x1 in 380..550)
            assertTrue(track.y1 in 600..750 && track.y2 in 200..350)
            assertTrue(track.endMs in 150L..260L)
            assertTrue(track.points.isEmpty())
            scrolls++
            return GroundedActionResult(true,"ack")
        }
    }
    @Test fun exactParserPreservesExtraInstructionsAndDeclaresDefault() {
        assertEquals(3,FeedBrowse.parse("刷抖音")!!.count)
        assertTrue(FeedBrowse.parse("刷抖音")!!.defaultCount)
        assertEquals(12,FeedBrowse.parse("在快手浏览十二条视频")!!.count)
        assertEquals(3,FeedBrowse.parse("刷三条抖音视频")!!.count)
        assertEquals(1,FeedBrowse.parse("抖音下一条")!!.count)
        for(input in listOf("刷抖音10分钟","刷抖音并点赞","刷抖音关注作者","刷抖音搜索旅行",
            "刷抖音评论不错","刷抖音只看旅游","刷抖音然后打赏","刷抖音直到看到猫"))
            assertNull(input,FeedBrowse.parse(input))
    }

    @Test fun timedRequestsMatchOnlyCompleteViewingCommands() {
        for(text in listOf("打开抖音刷三个视频，每个视频刷三秒钟","打开抖音，刷 3 个视频，每个 3 秒",
                "你帮我在抖音里看三条视频，每一条都看三秒。","抖音刷3个视频每条停留3秒钟"))
            assertEquals(text,FeedBrowse.Request("抖音",3,secondsPerItem=3),FeedBrowse.parse(text))
        assertEquals(12,FeedBrowse.parse("打开快手看两条短视频，每个视频播放十二秒")?.secondsPerItem)
        for(text in listOf("打开抖音刷三个视频每条3秒然后点赞","刷抖音三条每条0秒","刷抖音三条每条-3秒",
                "刷抖音三条每条3.5秒","不要打开抖音刷三个视频，每个视频刷三秒钟","抖音下一条每条3秒",
                "刷抖音三条每条3分钟","打开抖音刷三条快手，每条3秒"))
            assertNull(text,FeedBrowse.parse(text))
    }

    @Test fun timedFeedCountsFirstAndLastAndDoesNotSwipePastTheLastCard()=runTest {
        val cards=listOf(frame(),frame("第二段不同内容",2),frame("第三段视频内容",3))
        val p=Port(listOf(cards[0],cards[0])+cards.drop(1).flatMap { listOf(it,it,it) })
        val starts=mutableListOf<Pair<Long,Int>>()
        val request=FeedBrowse.parse("打开抖音刷三个视频，每个视频刷三秒钟")!!
        val result=FeedBrowse.run(request,p,pkg,7,{true},{starts+=testScheduler.currentTime to p.scrolls})
        assertTrue(result.reply,result.verified)
        assertEquals(3,result.completed)
        assertEquals(2,p.scrolls)
        assertEquals(listOf(0,1,2),starts.map { it.second })
        assertTrue((starts.map { it.first }+testScheduler.currentTime).zipWithNext().all { (a,b)->b-a>=3000 })
        assertEquals(8,p.reads)
        assertEquals(0,p.visualReads)
    }

    @Test fun timedFeedAbortsOnStaleCardOrChangedDisplayWithoutSwiping()=runTest {
        val request=FeedBrowse.parse("打开抖音刷1个视频，每个视频看3秒钟")!!
        for(end in listOf(frame("第二段视频内容",2),frame(display=9),frame().copy(imeVisible=true),frame())) {
            val p=Port(listOf(frame(),end))
            val result=FeedBrowse.run(request,p,pkg,7,{true},{})
            assertEquals(end==frame(),result.verified)
            assertEquals(0,p.scrolls)
        }
    }

    @Test fun missingAuthorRequiresStableCaptionAndThreeDistinctSideControls()=runTest {
        fun card(title:String,author:Boolean=false,controls:Int=3):UiSnapshot {
            val base=frame(title)
            val rail=listOf("评论","分享","收藏").take(controls).mapIndexed { i,label ->
                UiElement(10+i,"text",label,bounds=UiBounds(800,200+90*i,990,250+90*i))
            }
            return base.copy(elements=base.elements.filter { author || !it.label.startsWith("@") }+rail)
        }
        val one=card("这是第一个视频的介绍",true)
        val two=card("这是第二个视频的介绍")
        val command=FeedBrowse.Request("抖音",2,secondsPerItem=3)
        val ok=FeedBrowse.run(command,Port(listOf(one,one,one,two,two,two)),pkg,7,{true},{})
        assertTrue(ok.reply,ok.verified)
        for(end in listOf(card("这是第三个视频的介绍"),card("这是第二个视频的介绍",controls=2),
                two.copy(elements=two.elements.map { it.copy(resourceId="subtitle_caption") }))) {
            val p=Port(listOf(one,one,one,two,two,end))
            val result=FeedBrowse.run(command,p,pkg,7,{true},{})
            assertFalse(result.verified)
            assertEquals(1,result.completed)
            assertEquals(1,p.scrolls)
        }
    }

    @Test fun changingAppOrCancellingDuringDwellStopsFurtherActions()=runTest {
        val req=FeedBrowse.parse("打开抖音刷三个视频，每个视频刷三秒钟")!!
        val p=Port(listOf(frame()))
        val job=launch { FeedBrowse.run(req,p,pkg,7,{true},{}) }
        testScheduler.runCurrent()
        assertEquals(1,p.reads)
        job.cancel()
        job.join()
        assertEquals(0,p.scrolls)
        val result=FeedBrowse.run(req,p,pkg,7,{true},{p.foreground="com.Qunar"})
        assertFalse(result.verified)
        assertEquals(0,p.scrolls)
        assertEquals(0,result.completed)
    }

    @Test fun realCaptionChangeCompletesWithoutVisualFallbackOrExtraActions()=runTest {
        val p=Port(listOf(frame(),frame("第二段不同内容",2),frame("第二段不同内容",3),frame("第三段视频内容",4)))
        val progress=mutableListOf<String>()
        val result=FeedBrowse.run(FeedBrowse.Request("抖音",2),p,pkg,7,{true},progress::add)
        assertTrue(result.verified)
        assertEquals(2,result.completed)
        assertEquals(2,p.scrolls)
        assertEquals(0,p.visualReads)
        assertEquals(2,progress.size)
    }

    @Test fun naturalFramesCountersAndClockChangesCannotVerifyAnotherVideo()=runTest {
        val p=Port(listOf(frame("今天旅行 12:01",1),frame("今天旅行 12:02",2),frame("今天旅行 12:03",3)))
        val result=FeedBrowse.run(FeedBrowse.Request("抖音",1),p,pkg,7,{true},{})
        assertFalse(result.verified)
        assertEquals(0,result.completed)
        assertEquals(1,p.scrolls)
    }

    @Test fun switchingDisplayOrOpeningDialogStopsFurtherGestures()=runTest {
        val dialog=frame("新页面内容",2).copy(elements=frame().elements+UiElement(4,"dialog","请登录",bounds=UiBounds(100,200,900,800)))
        for(other in listOf(frame("新页面内容",2,8),dialog)) {
            val p=Port(listOf(frame(),other))
            val result=FeedBrowse.run(FeedBrowse.Request("抖音",3),p,pkg,7,{true},{})
            assertFalse(result.verified)
            assertEquals(1,p.scrolls)
            assertEquals(0,result.completed)
        }
    }

    @Test fun unknownAppAndUserPauseCannotDispatch()=runTest {
        val p=Port(listOf(frame()))
        assertFalse(FeedBrowse.run(FeedBrowse.Request("",1),p,"com.android.settings",7,{true},{}).verified)
        assertFalse(FeedBrowse.run(FeedBrowse.Request("抖音",1),p,pkg,7,{false},{}).verified)
        assertEquals(0,p.scrolls)
    }

    @Test fun subtitleAndChromeChangesDoNotSupplyItemIdentity() {
        val base=frame().copy(elements=listOf(
            UiElement(1,"text","@作者",resourceId="author",bounds=UiBounds(20,630,420,680)),
            UiElement(2,"text","视频字幕正在发生变化",resourceId="subtitle_caption",bounds=UiBounds(20,690,780,800))))
        assertTrue(FeedBrowse.identity(base).isEmpty())
    }

    @Test fun conversationalOpenThenBrowseKeepsTheHostAndCount() {
        for(input in listOf("你给我打开抖音，然后随机刷三条抖音","请帮我打开抖音，然后随便刷3条视频吧！",
            "先打开抖音再刷三条","打开抖音刷三条抖音视频","你帮我在抖音里随机刷三条短视频","抖音刷三条"))
            assertEquals(input,FeedBrowse.Request("抖音",3),FeedBrowse.parse(input))
        assertEquals(FeedBrowse.Request("快手",5),FeedBrowse.parse("启动快手，接着随机看五个视频"))
        assertEquals(FeedBrowse.Request("TikTok",2),FeedBrowse.parse("用 TikTok 刷两条"))
        for(input in listOf("打开抖音，然后刷三条快手","刷抖音给第一条点赞","打开抖音刷3条然后转发",
            "不要打开抖音刷三条","教我怎么打开抖音刷视频","打开抖音，往左划三条","刷抖音0条","打开抖音搜索三条新闻"))
            assertNull(input,FeedBrowse.parse(input))
    }
    @Test fun userRequestGetsThreeConfirmedVerticalSwipesThroughDelayedAndMixedFrames()=runTest {
        val one=frame()
        val two=frame("第二个视频的标题",2)
        val three=frame("第三个视频的标题",3)
        val four=frame("第四个视频的标题",4)
        val mixed=one.copy(elements=one.elements+two.elements)
        val p=Port(listOf(one.copy(elements=emptyList()),one,one,mixed,two,two,two,three,three,four,four))
        val request=FeedBrowse.parse("你给我打开抖音，然后随机刷三条抖音")!!
        val progress=mutableListOf<String>()
        val result=FeedBrowse.run(request,p,pkg,7,{true},progress::add)
        assertTrue(result.reply,result.verified)
        assertEquals(3,result.completed)
        assertEquals(3,p.scrolls)
        assertEquals(3,progress.size)
    }
    @Test fun drawerAndStaleTransitionNeverLeadToAnotherSwipe()=runTest {
        val menu=frame().copy(elements=frame().elements+UiElement(6,"list","",resourceId="menu_drawer",bounds=UiBounds(0,0,750,1000)))
        val noAction=Port(listOf(menu))
        val req=FeedBrowse.Request("抖音",3)
        assertFalse(FeedBrowse.run(req,noAction,pkg,7,{true},{}).verified)
        assertEquals(0,noAction.scrolls)
        for(f in listOf(menu,frame(),frame().copy(widthPx=2400,heightPx=1080),frame().copy(imeVisible=true))) {
            val p=Port(listOf(frame(),frame("一闪而过的内容",2),f))
            val outcome=FeedBrowse.run(req,p,pkg,7,{true},{})
            assertFalse(outcome.verified)
            assertEquals(0,outcome.completed)
            assertEquals(1,p.scrolls)
        }
    }
}
