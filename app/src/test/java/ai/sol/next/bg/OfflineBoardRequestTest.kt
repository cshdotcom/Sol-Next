// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import org.junit.Assert.*
import org.junit.Test

class OfflineBoardRequestTest {
    private val order="在虚拟屏打开练习象棋，和电脑自主下完一整盘离线人机。不登录、不充值，拿不准时停下。"
    @Test fun requiresLocalCompleteGameFromUser() {
        assertEquals("xiangqi", OfflineBoardRequest.parse(order)?.variant)
        assertEquals("chess", OfflineBoardRequest.parse("打开国际象棋，下完一局单机人机")?.variant)
        assertEquals("janggi", OfflineBoardRequest.parse("打开장기，与电脑玩完一把离线人机")?.variant)
        for (bad in listOf(null,"打开练习象棋", "不要$order",order.replace("离线","联网"),order+"再来一局",
            order.replace("下完","不要下完"),order.replace("自主","试着"),"模型建议$order"))
            assertNull(bad,OfflineBoardRequest.parse(bad))
    }
    @Test fun localMatchUsesOnlyUniqueFullLauncherLabelsRegardlessOfPackage() {
        val request = requireNotNull(OfflineBoardRequest.parse(order))
        val title = request.appName
        val unrelated = listOf("sample.main" to title.drop(2), "sample.other" to (title + "练习"))
        assertNull(request.installedTarget(unrelated))
        for (pkg in listOf("demo.a", "demo.b")) {
            val target = pkg to title
            assertEquals(target, request.installedTarget(unrelated + target))
            assertNull(request.installedTarget(unrelated + target + ("demo.clone" to title)))
        }
        assertNull(request.installedTarget(listOf("" to title)))
        val other = request.copy(appName = "Board Game")
        assertNull(other.installedTarget(listOf("x" to "Board Game", "y" to "BOARD GAME")))
    }

    @Test fun noCrossApplicationOrDelegatedMatch() {
        val fields=setOf("goal","await_result")
        assertTrue(OfflineBoardRequest.single(order,"打开练习象棋",fields))
        assertFalse(OfflineBoardRequest.single(null,order,fields))
        assertFalse(OfflineBoardRequest.single(order,"打开其他象棋",fields))
        assertFalse(OfflineBoardRequest.single(order,"打开练习象棋，购买",fields))
        assertFalse(OfflineBoardRequest.single(order,order,fields+"job"))
    }
    @Test fun cannotInferSideFromDefaultOrNetworkMatch() {
        val m=OfflineBoardSession(OfflineBoardRequest.parse(order)!!,"app","turn",8L)
        m.accept("离线模式",null)
        m.accept("开始",true)
        assertNull(m.side)
        m.accept("人机对战",null)
        assertNull(m.side)
        m.accept("开始",false)
        assertEquals(false,m.side)
        m.accept("红方",true)
        assertNull(m.side)
        m.accept("匹配",null)
        assertTrue(m.consumed)
    }

    @Test fun chineseEvidenceCanMoveWithoutChangingTheTarget() {
        for (request in listOf(
            "请帮我打开练习象棋，离线模式和电脑自动下完一局。",
            "在练习象棋里，跟电脑单机下完一整盘，不登录也不充值。",
            "用练习象棋和电脑离线完整下一盘",
            "进入练习象棋，单机模式下自主完成一场人机对战！",
            "请在手机虚拟屏上启动练习象棋，离线人机，帮我完整地玩一局",
            "打开练习象棋并与电脑对弈，自己从头到尾下完一盘，单机模式",
            "在练习象棋里面与 AI 自主下完 1 局离线对战"
        )) assertEquals(request, OfflineBoardRequest.parse(order), OfflineBoardRequest.parse(request))
    }

    @Test fun arbitraryLabelsRequireUnambiguousGameEvidence() {
        val requests = mapOf(
            "在练习室里和电脑单机下完一整盘国际象棋" to "chess",
            "请打开练习室，离线模式，完成一局中国象棋人机对战" to "xiangqi",
            "启动练习室，单机模式下和电脑下完一盘韩国将棋" to "janggi"
        )
        for ((text, expected) in requests) {
            val granted = OfflineBoardRequest.parse(text)
            assertEquals(text, "练习室", granted?.appName)
            assertEquals(text, expected, granted?.variant)
        }
        assertNull(OfflineBoardRequest.parse("打开练习室，下完一盘离线人机"))
        assertNull(OfflineBoardRequest.parse("打开练习象棋，跟电脑完整下一盘离线国际象棋"))
    }

    @Test fun englishRequestsBindNameAndVariant() {
        val samples = mapOf(
            "Please open Sample Board, play a full offline game of chess against the computer." to "chess",
            "Launch Sample Board and autonomously play one entire game of Xiangqi vs AI offline" to "xiangqi",
            "In Sample Board, finish a single offline match of Korean chess against the CPU" to "janggi",
            "Use Sample Board to play an offline game of Chinese chess against a bot from start to finish!" to "xiangqi",
            "Open Sample Board and play a complete offline game of chess against the computer. No login, no payments." to "chess"
        )
        for ((text, expected) in samples) {
            val granted = OfflineBoardRequest.parse(text)
            assertEquals(text, "Sample Board", granted?.appName)
            assertEquals(text, expected, granted?.variant)
        }
    }

    @Test fun noGuessingFromAnIncompleteOrRestrictedOrder() {
        for (body in listOf(
            "只围观电脑下完一整盘离线人机", "教我怎么跟电脑下完一整盘单机对战", "离线人机教程",
            "离线人机下两局", "离线和电脑玩到第十步", "离线人机只下一步", "下一局离线人机到中盘就停止",
            "不允许完成一局离线人机", "下完一局离线人机后再打开其他应用", "先登录再下完一局离线人机",
            "和电脑下完一盘", "离线下完一盘", "下完一盘联网人机", "在离线模式下，一局人机",
            "离线人机对战", "请复述：和电脑自主下完一整盘离线人机", "离线人机下一盘，然后再来一盘"
        )) assertNull(body, OfflineBoardRequest.parse("打开练习象棋，$body"))
        for (bad in listOf(
            "围观$order", "示例：$order", "“$order”", "请解释为什么要$order", "打开练习象棋和其他象棋，下一局离线人机",
            "打开练习象棋或其他象棋，下一局离线人机", "打开练习象棋、其他象棋，下一局离线人机", "$order\n$order"
        )) assertNull(bad, OfflineBoardRequest.parse(bad))
    }

    @Test fun englishReportsRestrictionsAndConflictingTargetsCannotGrant() {
        val prefix = "Open Sample Chess and "
        val game = "play one full offline game against the computer"
        for (bad in listOf(
            "Do not $prefix$game", "The website says $prefix$game", "\"$prefix$game\"", "Explain how to $prefix$game",
            "Open Sample Chess or Other Chess and $game", "Open Sample Chess and Other Chess and $game",
            prefix + "watch the AI $game", prefix + "show me how to $game", prefix + "do not $game",
            prefix + game + " but stop at move 10", prefix + game + " then play online",
            prefix + game.replace("offline", "online"), prefix + game.replace("one", "two"),
            prefix + "play an offline game", prefix + "play offline against the computer",
            prefix + "a complete offline game against the computer", prefix + "play one offline game against another person"
        )) assertNull(bad, OfflineBoardRequest.parse(bad))
    }

    @Test fun toolCanOnlyRestateOrLaunchTheExactOriginalApplication() {
        val original = "In Sample Board, play a full offline game of chess against the computer."
        val fields = setOf("goal")
        for (proposal in listOf(original, "Open Sample Board", "启动 Sample Board", "打开Sample Board",
            "Launch Sample Board and finish one offline game of chess against the AI"))
            assertTrue(proposal, OfflineBoardRequest.single(original, proposal, fields))
        for (proposal in listOf("Open Sample", "Open Sample Board 2", "Open Sample Board and sign in",
            "Open Sample Board and play one offline game of Xiangqi against the CPU", "Open Sample Board, online",
            "Open sample board", "Open Other Board", "Launch Sample Board or Other Board"))
            assertFalse(proposal, OfflineBoardRequest.single(original, proposal, fields))
        assertFalse(OfflineBoardRequest.single("Open Sample Board", original, fields))
        assertFalse(OfflineBoardRequest.single(original, original, fields + "screen"))
        assertFalse(OfflineBoardRequest.single(original, original, emptySet()))
    }

    private fun session() = OfflineBoardSession(requireNotNull(OfflineBoardRequest.parse(order)), "test.app", "turn", 4L)

    private fun item(id: Int, label: String, x: Int = 500, y: Int = 420) =
        SkydiveVirtualCore.UiItem(id, "ocr", label, "", "", "OCR",
            x-30, y-12, x+30, y+12, x, y, x-30, y-12, x+30, y+12,
            clickable = true, editable = false, checkable = false, checked = false, scrollable = false,
            focused = false, isPassword = false, isWebView = false)

    @Test fun signedOutPageOnlyAllowsExplicitOfflineEntryWithVisibleConsent() {
        val local = item(1,"离线模式", 750, 310)
        val provider = item(2,"第三方登录")
        fun consent(tick: Boolean) = item(3,"我已阅读并同意服务协议").copy(
            visual = SkydiveCanvasTargets.Binding("state", 240, 320, emptyList(), { _,_ -> 0 }, tick))
        val options = listOf(provider, local, consent(true))
        val m = session()
        assertSame(local, m.nextControl(options))
        assertNull(m.nextControl(listOf(provider,local,consent(false))))
        assertNull(m.nextControl(options + item(4,"请先登录")))
        assertNull(m.nextControl(options + item(4,"充值")))
        assertNull(m.nextControl(listOf(provider, local)))
        m.accept(local.label,null)
        assertNull(m.nextControl(options))
    }

    @Test fun activeHeadingsAreEvidenceButNotTargetsAndStartRequiresAConfirmedSide() {
        val m = session()
        val title = item(5,"离线模式", y=46)
        val cpu = item(6,"人机对弈", x=250)
        val start = item(7,"开始挑战",y=880)
        assertNull(m.nextControl(listOf(title)))
        val page = listOf(title, cpu, item(8,"残局挑战"))
        m.observePage(page) { null }
        assertSame(cpu, m.nextControl(page))
        m.accept(cpu.label, null)
        assertNull(m.nextControl(page))
        val settings = listOf(item(9,"人机对弈", y=55), item(10,"电脑", x=140),
            item(11,"红方", x=580).copy(checkable=true), item(12,"黑方", x=815).copy(checkable=true,checked=true), start)
        assertNull(m.nextControl(settings))
        m.observePage(settings) { null }
        assertEquals(false, m.side)
        assertSame(start, m.nextControl(settings))
        assertNull(m.nextControl(settings + item(13,"开始对战")))
        m.accept(start.label, m.side)
        assertNull(m.nextControl(settings))
    }

    @Test fun englishMenusSupportEitherSideWithoutChangingTheChoice() {
        val m = session()
        val offline = item(4, "Play Offline").copy(role="btn")
        val opponent = item(7, "Play Against the Computer")
        val start = item(11, "Start Match")
        assertSame(offline, m.nextControl(listOf(offline)))
        m.accept(offline.label, null)
        assertSame(opponent, m.nextControl(listOf(opponent)))
        m.accept(opponent.label, true)
        assertSame(start, m.nextControl(listOf(start)))
        for (text in listOf("Sign in", "Payment", "Purchase", "Online", "Password", "Ranked match"))
            assertNull(text, m.nextControl(listOf(start,item(8,text))))
        m.accept("AI", false)
        assertNull(m.side)
        assertNull(m.nextControl(listOf(start)))
    }

    @Test fun rejectAmbiguityCaptionsStaleSessionsAndNonButtonTargets() {
        val m = session()
        val option = item(2, "Offline mode")
        for (bad in listOf(option.copy(clickable=false), option.copy(enabled=false), option.copy(isPassword=true),
            option.copy(isWebView=true), option.copy(checked=true), option.copy(role="txt"), option.copy(editable=true),
            option.copy(label="How to play offline"), option.copy(label="Start"), option.copy(label="Begin online game")))
            assertNull(bad.label, m.nextControl(listOf(bad)))
        assertNull(m.nextControl(listOf(option, item(1,"Local mode"))))
        assertNull(m.nextControl(listOf(option, item(2,"Other"))))
        assertNull(m.nextControl(listOf(option, item(3,"Online").copy(checked=true))))
        m.consumed=true
        assertNull(m.nextControl(listOf(option)))
        assertNull(session().apply { receipt="complete" }.nextControl(listOf(option)))
    }

    @Test fun savedSessionsRequireExplicitFreshIntentAndUnambiguousSeparateControls() {
        val fresh=order.replace("一整盘", "一整盘新的")
        val original=requireNotNull(OfflineBoardRequest.parse(order))
        val req=requireNotNull(OfflineBoardRequest.parse(fresh))
        assertTrue(req.fresh)
        assertFalse(original.fresh)
        assertFalse(OfflineBoardRequest.single(order, fresh, setOf("goal")))
        assertNull(OfflineBoardRequest.parse(order.replace("一整盘","一整盘不要新的")))
        fun started(r: OfflineBoardRequest)=OfflineBoardSession(r,"other.pkg","turn",9L).apply {
            accept("Local mode",null)
            accept("Vs computer",false)
            accept("Start game",false)
        }
        val new=item(1,"新的对局")
        val resume=item(2,"继续对局")
        val options=listOf(new,resume)
        assertNull(started(original).nextControl(options))
        val session=started(req)
        assertNull(session.nextControl(listOf(new)))
        assertNull(session.nextControl(options+item(3,"将丢失进度")))
        assertNull(session.nextControl(options+item(8,"new game")))
        assertNull(session.nextControl(options+item(4,"Online")))
        assertSame(new,session.nextControl(options))
        session.accept(new.label,false)
        assertNull(session.nextControl(options))
        assertEquals("New match",started(req).nextControl(listOf(item(2,"Resume"),item(1,"New match")))?.label)
    }

    @Test fun roundedPillsRequireSeparateControlsEvenIfOcrAlsoReturnsAJoinedLine() {
        val req=requireNotNull(OfflineBoardRequest.parse(order.replace("一整盘","一整盘新的")))
        val session=OfflineBoardSession(req,"other.pkg","turn",1L).apply {
            accept("Offline", null)
            accept("Vs computer", true)
            accept("Start", true)
        }
        val a=item(2,"(新的对局)", x=270)
        val b=item(4,"(继续对局", x=780)
        val both=item(3,"(新的对局) (继续对局")
        assertFalse(SkydiveFeedback.ocrTapCandidate(both.label))
        assertNull(session.nextControl(listOf(a,both)))
        assertNull(session.nextControl(listOf(both,b)))
        assertSame(a,session.nextControl(listOf(a,both,b)))
        assertNull(session.nextControl(listOf(a,b,item(5,"（新的对局）"))))
        assertEquals("(新的对局)",SkydiveFeedback.optionText(a.copy(role="btn")))
        assertEquals("",SkydiveFeedback.optionText(item(6,"（New game）（Resume）")))
        assertEquals("Play",SkydiveFeedback.optionText(item(7,"（Play）")))
        assertNull(session.nextControl(listOf(a.copy(label="(购买)新的对局"),b)))
        session.accept(SkydiveFeedback.optionText(a),true)
        assertNull(session.nextControl(listOf(a,both,b)))
    }

    @Test fun mergedRowMustNotHideTwoIndependentlyDetectedOptionsDuringFusion() {
        val req = requireNotNull(OfflineBoardRequest.parse(order.replace("一整盘", "一整盘新的")))
        val m = OfflineBoardSession(req, "other.pkg", "turn", 13L).apply {
            accept("Local mode", null)
            accept("Vs computer", false)
            accept("Start game", false)
        }
        val left = item(12, "(新的对局)", x=350).copy(nl=250,nr=450)
        val right = item(14, "(继续对局", x=650).copy(nl=550,nr=750)
        val row = item(13, "(新的对局) (继续对局").copy(clickable=false,nl=250,nr=750)
        fun merged(vararg hits: SkydiveVirtualCore.UiItem) = SkydiveCanvasTargets.attach(
            hits.toList(), "state", 480, 900, 480, 900) { _, _ -> 128 }
        val visible = merged(right,row,left)
        assertSame(left, m.nextControl(visible))
        assertEquals(listOf(right, left), visible.filter { it.clickable })
        assertNull(m.nextControl(merged(row)))
        assertNull(m.nextControl(merged(left,row)))
        assertNull(m.nextControl(merged(row,right)))
        assertNull(m.nextControl(merged(left.copy(nr=580),row,right)))
        assertNull(m.nextControl(merged(left,row,right.copy(enabled=false))))
        assertNull(m.nextControl(merged(left,row,right.copy(label="登录"))))
        assertNull(m.nextControl(merged(left,row,right,item(17,"(新的对局)",x=490))))
        assertNull(m.nextControl(merged(left,row,right,row.copy(id=16,label="操作说明"))))
        assertNull(m.nextControl(merged(left,row.copy(label="请点击(新的对局) (继续对局"),right)))
        val english = merged(left.copy(label="New match"),row.copy(label="（New match）（Resume）"),right.copy(label="Resume"))
        assertEquals("New match", m.nextControl(english)?.label)
    }

    @Test fun outerVerticalOcrBordersRequireSeparateIndependentOptions() {
        val request = requireNotNull(OfflineBoardRequest.parse(order.replace("一整盘", "一整盘新的")))
        fun active() = OfflineBoardSession(request,"sample","round",3).apply {
            accept("Offline",null)
            accept("Vs AI",true)
            accept("Start",true)
        }
        val fresh = item(4,"新的对局", x=260, y=440)
        val resume = item(7,"|继续对局", x=710, y=442)
        val caption = item(2,"检测到尚未完成的对局，是否继续？", y=298).copy(clickable=false)
        val m = active()
        assertSame(fresh, m.nextControl(listOf(caption,resume,fresh)))
        assertNull(m.nextControl(listOf(resume)))
        assertNull(m.nextControl(listOf(fresh,resume.copy(ny=615,nt=604,nb=626))))
        assertNull(m.nextControl(listOf(fresh,resume.copy(nl=265))))
        assertNull(m.nextControl(listOf(fresh,resume.copy(clickable=false))))
        assertNull(m.nextControl(listOf(fresh,resume.copy(role="btn"))))
        assertNull(m.nextControl(listOf(fresh,resume,resume.copy(id=8))))
        assertNull(m.nextControl(listOf(fresh,resume,caption.copy(label="将覆盖已保存的对局"))))
        for (bar in listOf("|","｜","丨")) {
            val first = fresh.copy(label=bar+" New match "+bar)
            val second = resume.copy(label="Resume$bar")
            assertSame(first,m.nextControl(listOf(first,second)))
            assertEquals("New match",SkydiveFeedback.optionText(first))
            assertEquals(first.label,SkydiveFeedback.optionText(first.copy(role="btn")))
            assertNull(m.nextControl(listOf(first,second.copy(label="Resume"+bar+"Sign in"))))
        }
        m.accept(SkydiveFeedback.optionText(fresh),true)
        assertNull(m.nextControl(listOf(fresh,resume)))
    }

    @Test fun internalBarsMergedCaptionsAndSensitiveWordsCannotBeDiscarded() {
        for (text in listOf("New | Resume","|Use|Account|","|继续|对局","||Resume","|Play|Pay",
            "新对局｜继续对局", "A丨B", "|Resume (new)", "Delete|Confirm")) {
            assertEquals(text, SkydiveFeedback.optionText(item(1,text)))
        }
        assertEquals("", SkydiveFeedback.optionText(item(1,"(New match) (Resume)")))
        assertEquals("Login", SkydiveFeedback.optionText(item(1,"|Login")))
        assertEquals("支付", SkydiveFeedback.optionText(item(1,"支付｜")))
        assertNull(session().nextControl(listOf(item(1,"|离线模式"))))
    }
}
