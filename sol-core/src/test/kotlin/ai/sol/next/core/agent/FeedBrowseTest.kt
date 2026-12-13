package ai.sol.next.core.agent

import ai.sol.next.core.graph.OsDriverPort
import ai.sol.next.core.graph.MultiTouchTrack
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class FeedBrowseTest {
    private val pkg="com.ss.android.ugc.aweme"
    private fun frame(caption:String="第一段内容",epoch:Long=1,display:Int=7)=UiSnapshot(epoch,display,pkg=pkg,
        frameDHash=epoch.toString(),elements=listOf(
            UiElement(1,"text","@旅行作者",resourceId="author",bounds=UiBounds(20,630,420,680)),
            UiElement(2,"text",caption,resourceId="video_desc",bounds=UiBounds(20,690,780,800)),
            UiElement(3,"text",epoch.toString(),resourceId="like_count",bounds=UiBounds(900,450,990,500))))
    private inner class Port(val frames:List<UiSnapshot>):OsDriverPort {
        var reads=0;var scrolls=0;var visualReads=0
        override fun isConnected()=true
        override fun currentForegroundPackage()=pkg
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
