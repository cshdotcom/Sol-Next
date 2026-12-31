// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.bg.SkydiveVirtualCore.UiItem
import kotlin.math.abs

/** Only the original chat message can authorize one local match. A plan, a
 * tool argument, OCR instructions or a remote page cannot create this grant. */
internal data class OfflineBoardRequest(val appName:String, val variant:String, val firstColor:String, val secondColor:String, val fresh:Boolean=false) {
    // No alias or cached package is sufficient to authorize a whole game.
    // Resolve the user's complete launcher label against a fresh inventory.
    fun installedTarget(installed: List<Pair<String, String>>): Pair<String, String>? =
        installed.singleOrNull { it.second.equals(appName, ignoreCase = true) }
            ?.takeIf { it.second == appName && it.first.isNotBlank() }

    companion object {
        // Anchor the application at the start of an imperative. Do not search for a
        // possible instruction inside quoted text, a report, or another task.
        private val launch = Regex(
            """^(?:(?:请|麻烦)?(?:帮我|替我)?(?:在(?:手机)?虚拟屏上?)?(?:打开|启动|进入|使用|用|在)""" +
                """|(?:please +)?(?:open|launch|use|in|on) +) *""", RegexOption.IGNORE_CASE
        )
        private val boundary = Regex(
            """[，,。；;]|(?:里面|里|中|上)?(?=并|然后|帮我|替我|请|自主|自动|独立|完整|离线|单机|本地|跟|和|与|玩|下|完成|进行)""" +
                """| +(?=and |then |to |play |finish |complete |offline )""", RegexOption.IGNORE_CASE
        )
        private val label = Regex("""[\p{L}\p{N}][\p{L}\p{N} ._-]{0,47}""")
        private val invalidLabel = Regex(
            """打开|启动|进入|使用|及|或|与|和|再|另|别|不|勿|禁止|取消|停止|退出|登录|支付|充值|联网|在线|联机|观看|围观|教程|提示|示例|演示|只看|试着|如何""" +
                """|(?<![a-z])(?:open|launch|use|and|or|then|also|not|no|never|stop|online|watch|observe|tutorial|example|prompt|how|try)(?![a-z])""",
            RegexOption.IGNORE_CASE
        )
        private val kind = Regex(
            """国际象棋|中国象棋|象棋|韩国将棋|장기|(?:chinese|korean) +chess|(?:xiangqi|janggi)(?: +chess)?|chess""",
            RegexOption.IGNORE_CASE
        )
        private fun variant(word:String) = when (word.lowercase().replace(" ", "")) {
            "国际象棋", "chess" -> "chess"
            "韩国将棋", "장기", "koreanchess", "janggi", "janggichess" -> "janggi"
            else -> "xiangqi"
        }

        // Consume the entire request, not just a bag of matching keywords.
        // Each kind of evidence can occur in a different order. Extra actions,
        // unrecognised qualifications and partial-game limits fail closed.
        private enum class Part { LOCAL, OPPONENT, HUMAN_VS_AI, PLAY, GAME, ONE, KIND, GUARD, FRESH, LINK }
        private val unique = setOf(Part.FRESH, Part.PLAY, Part.GAME, Part.ONE, Part.OPPONENT, Part.HUMAN_VS_AI)
        private val vocabulary = listOf(
            Part.FRESH to Regex("""新开|从开局开始|从头开始|全新的?|新的|new|fresh"""),
            Part.GUARD to Regex("""(?:请|也|并且)?(?:不|不要|禁止|无需)(?:登录|登陆|充值|付费|支付|联网)|(?:拿不准|不确定|有异常)(?:时|就)?(?:停下|停止)|(?:no |do not |without )(?:login|logging in|log in|payments?|paying|purchases?)|stop if (?:unsure|uncertain)"""),
            Part.LOCAL to Regex("""(?:离线|单机|本地)(?:模式(?:下(?!完))?)?|offline(?: mode)?|local mode"""),
            Part.HUMAN_VS_AI to Regex("""人机(?:对战|对弈|模式|比赛|局)?"""),
            Part.OPPONENT to Regex("""(?:和|与|跟|对阵|对战)? *(?:电脑|机器|人工智能|ai|cpu)(?:对手|对战|对弈)?|(?:against |vs\.? |versus |with )(?:the |an? )?(?:computer|cpu|ai|bot)(?: opponent)?"""),
            Part.PLAY to Regex("""下完|走完|玩完|打完|完成|进行|下|玩|打|play(?: through)?|finish|complete(?= (?:an?|one|1) )"""),
            Part.GAME to Regex("""(?:一整|完整的?一|一|1|整) *(?:盘|局|把|场)|game|match"""),
            Part.ONE to Regex("""one(?: single)?|a single|an?|1"""),
            Part.KIND to kind,
            Part.LINK to Regex("""并且|并|然后|帮我|替我|请|自主|自动|独立|自己|全程|自行|为我|完整地?|从头到尾|直到结束|对战|对弈|模式|在|用|里面|里|中|上|的|地|and|then|to completion|to|of|in|the|full|complete|entire|from start to finish|autonomously|automatically|by yourself|for me""")
        )
        private val separators = Regex("""[，,。；;、 ]+|\. +""")

        fun parse(order:String?):OfflineBoardRequest? {
            if (order == null || order.length !in 8..384 || order.any(Char::isISOControl)) return null
            val text = order.trim().trimEnd('。', '.', '!', '！')
            val start = launch.find(text)?.value?.length ?: return null
            val end = boundary.find(text, start) ?: return null
            val target = text.substring(start, end.range.first).trim()
            val name = if (text.take(start).trimEnd().endsWith("在")) target.removeSuffix("里面").removeSuffix("里").removeSuffix("中") else target
            if (!label.matches(name) || invalidLabel.containsMatchIn(name)) return null
            val kinds = kind.findAll(name).map { variant(it.value) }.toMutableSet()
            val body = separators.replace(text.substring(end.range.last + 1).lowercase(), " ").trim()
            val seen = mutableSetOf<Part>()
            var englishGame = false
            var cursor = 0
            while (cursor < body.length) {
                val (part, token) = vocabulary.firstNotNullOfOrNull { (part, pattern) ->
                    pattern.matchAt(body, cursor)?.takeUnless {
                        it.value.last() in 'a'..'z' && (body.getOrNull(it.range.last + 1) ?: ' ') in 'a'..'z'
                    }?.let { part to it.value }
                } ?: return null
                if (part == Part.KIND) kinds += variant(token)
                if (part == Part.GAME) englishGame = token == "game" || token == "match"
                if (!seen.add(part) && part in unique) return null
                cursor += token.length
                if (body.getOrNull(cursor) == ' ') cursor++
            }
            if (Part.LOCAL !in seen || Part.PLAY !in seen || Part.GAME !in seen ||
                Part.OPPONENT !in seen && Part.HUMAN_VS_AI !in seen || englishGame != (Part.ONE in seen)) return null
            val fresh = Part.FRESH in seen
            return when (kinds.singleOrNull()) {
                "chess" -> OfflineBoardRequest(name, "chess", "light", "dark", fresh)
                "xiangqi" -> OfflineBoardRequest(name, "xiangqi", "red", "dark", fresh)
                "janggi" -> OfflineBoardRequest(name, "janggi", "blue", "red", fresh)
                else -> null
            }
        }

        fun single(original:String?, proposal:String, fields:Set<String>):Boolean {
            if ("goal" !in fields || fields.any { it != "goal" && it != "await_result" }) return false
            val req = parse(original) ?: return false
            if (proposal == original || parse(proposal) == req) return true
            val goal = proposal.trim().trimEnd('。', '.')
            val prefix = launch.find(goal)?.value ?: return false
            if (listOf("打开", "启动", "进入", "open", "launch").none { prefix.trimEnd().endsWith(it, ignoreCase = true) }) return false
            return goal.removePrefix(prefix) == req.appName
        }
    }
}

/** Learn the side from the actual computer selector, never from the row
 * nearest the user, the last match, or a particular app's default. */
internal class OfflineBoardSession(val request:OfflineBoardRequest,val pkg:String,val turn:String,val ticket:Long) {
    var consumed=false
    private var local=false
    private var computer=false
    private var computerFirst:Boolean?=null
    private var conflict=false
    private var started=false
    private var replacementChosen=false
    private val newSession=Regex("(?:新(?:的)?|另开)(?:一)?(?:局|盘|对局|游戏|比赛)|(?:start)?(?:a)?new(?:game|match)")
    private val resumeSession=Regex("继续(?:上次)?(?:对局|游戏|比赛)?|续局|(?:continue|resume)(?:game|match)?")
    private val caution=Regex("删除|覆盖|丢失|清空|损失|扣除|放弃|认输|不可恢复|delete|overwrite|discard|lose|forfeit")
    private fun key(label:String) = label.trim().lowercase().replace(" ","")
    private fun option(item:UiItem) = key(SkydiveFeedback.optionText(item))
    private val localChoice = Regex("(?:离线|单机|本地)(?:模式|对战|游戏)?|(?:offline|local)(?:mode|play|game)?|playoffline")
    private val cpuChoice = Regex("(?:人机|电脑|ai|cpu)(?:对战|对弈|练习|模式|挑战)?|(?:对战|挑战)(?:电脑|ai)|(?:vs[.]?|playagainst|against|playvs[.]?)(?:the)?(?:computer|ai|cpu)|computer")
    private val beginChoice = Regex("开始(?:对战|对局|对弈|挑战|游戏|比赛)?|开局|start(?:game|match|challenge)?|play")
    private val blocked = Regex("充值|支付|购买|付费|付款|订阅|验证码|密码|请先?登[录陆入]|需要登[录陆入]|确认登[录陆入]|同意并|确认同意|purchase|payment|checkout|subscribe|password|verificationcode|loginrequired|signinrequired|pleaselogin|pleasesignin")
    private val network = Regex("联网|匹配|排位|在线|好友|联机|多人|online|ranked|matchmaking|multiplayer|pvp")
    private val colorLabel = Regex("(红|黑|白|蓝)方|red|black|blue|white")

    /** Resolve only a missing intent from the current page. This does not
     * dispatch an input or record success. The caller still pins the live
     * package, turn, observation and element before a single dispatch. */
    fun nextControl(items:List<UiItem>):UiItem? {
        if (consumed || replacementChosen || conflict || receipt != null || turn.isBlank() || pkg.isBlank()) return null
        val hasColors = items.any { colorLabel.matches(option(it)) }
        // A saved game can belong to the user. Never abandon it on the
        // strength of a tool argument or a generic request to play a game.
        val wanted = when {
            started -> {
                if (!request.fresh || side == null || items.any { caution.containsMatchIn(key(it.label)) }) return null
                val resume=items.singleOrNull { resumeSession.matches(option(it)) && it.clickable && it.enabled } ?: return null
                val fresh=items.singleOrNull { newSession.matches(option(it)) } ?: return null
                if (resume.id == fresh.id || fresh.ny !in 180..850 || resume.ny !in 180..850) return null
                // A border-normalized OCR label is only evidence as one of
                // two distinct, enabled options on the same visible row.
                if (SkydiveFeedback.hasVerticalBorder(fresh) || SkydiveFeedback.hasVerticalBorder(resume)) {
                    if (listOf(fresh, resume).any { it.role != "ocr" || it.visual != null ||
                            !it.clickable || !it.enabled || it.isWebView || it.checked || it.scrollable ||
                            it.nl >= it.nr || it.nt >= it.nb } ||
                        fresh.nr >= resume.nl && resume.nr >= fresh.nl ||
                        fresh.ny !in resume.nt..resume.nb || resume.ny !in fresh.nt..fresh.nb) return null
                }
                newSession
            }
            !local -> localChoice
            !computer && !hasColors -> cpuChoice
            side != null -> beginChoice
            else -> return null
        }
        val consent = items.any { (it.visual as? SkydiveCanvasTargets.Binding)?.markVisible == true ||
            (it.checkable && it.checked && key(it.label).contains(Regex("协议|隐私|terms|privacy"))) }
        var target: UiItem? = null
        for (item in items) {
            val text = key(item.label)
            val visual = item.visual
            if (visual is SkydiveGridTargets.Cell || visual is SkydiveCanvasTargets.Binding && !visual.markVisible ||
                item.isPassword || item.editable || blocked.containsMatchIn(text) ||
                blocked.containsMatchIn(key(item.hint)) || network.containsMatchIn(text) && (local || item.checked)) return null
            // A signed-out landing page may offer independent offline entry.
            // Never accept consent, credentials, or a prompt to sign in.
            if ((SkydiveFeedback.signInControl(item.label) || SkydiveFeedback.signInControl(option(item))) &&
                (local || !consent || !item.clickable || option(item) in setOf("登录","登陆","登入","login","signin"))) return null
            if (!wanted.matches(option(item)) || !item.clickable) continue
            if (!started && SkydiveFeedback.hasVerticalBorder(item)) return null
            // The tree's TOP_BAR may include OCR headings marked as clickable.
            if (item.ny < 150 || !item.enabled || item.checked || item.scrollable || item.isWebView ||
                visual != null || item.role !in setOf("btn","ocr","toggle") || target != null) return null
            target = item
        }
        return target?.takeIf { candidate -> items.count { it.id == candidate.id } == 1 }
    }
    private var selectionProblem="未见电脑选边控件"
    var receipt:String?=null
    val missing:String get()=when {
        !local -> "未核实离线模式"
        !computer -> "未核实电脑对手"
        conflict -> "电脑两次选边证据冲突"
        computerFirst==null -> selectionProblem
        else -> "已确认"
    }
    private fun remember(side:Boolean?) {
        if(side==null || conflict) return
        if(computerFirst!=null && computerFirst!=side) { conflict=true;computerFirst=null;return }
        computerFirst=side
    }
    // Page titles confirm an accepted transition independently of a pending
    // receipt. Never interpret a menu of selectable game modes as the active one.
    fun observePage(items:List<UiItem>, capture:()->GridImage?) {
        val heading=items.filter { it.ny<100 && it.nx in 310..690 && it.visual==null }
            .singleOrNull()?.label?.trim()?.lowercase()?.replace(" ","")
        if(heading in setOf("离线模式","单机模式","offline","offlinemode")) local=true
        if(local && heading in setOf("人机对战","人机对弈","vscomputer","vsai")) computer=true
        if (local && computer) remember(selector(items,capture))
    }
    val side:Boolean? get() = if (local && computer) computerFirst else null
    fun accept(label:String, selected:Boolean?) {
        val choice=label.trim().lowercase().replace(" ","")
        if (localChoice.matches(choice)) local=true
        if (cpuChoice.matches(choice)) computer=true
        if (started && newSession.matches(choice)) replacementChosen=true
        if (beginChoice.matches(choice)) started=true
        if (choice.contains(Regex("联网|匹配|排位|在线|登录|好友|联机|online|pvp"))) consumed=true
        if (choice.matches(Regex("(?:红|黑|白|蓝)方|red|black|blue|white"))) {
            computerFirst=null
            conflict=false
        }
        else if (local && computer) remember(selected)
    }
    fun selector(items:List<UiItem>, capture:()->GridImage?):Boolean? {
        val cpu=items.singleOrNull { it.label.trim().lowercase() in setOf("电脑","电脑方","ai","cpu","computer") } ?: return null
        selectionProblem="未见同一行的两方选项"
        fun color(name:String)=items.singleOrNull {
            abs(it.ny-cpu.ny)<20 && when(it.label.trim().lowercase()) {
                "红方","red" -> "red"
                "黑方","black" -> "dark"
                "白方","white" -> "light"
                "蓝方","blue" -> "blue"
                else -> ""
            } == name
        }
        val first=color(request.firstColor) ?: return null
        val second=color(request.secondColor) ?: return null
        if (first.nr>=second.nl && second.nr>=first.nl) return null
        if (first.checkable && second.checkable && first.checked!=second.checked) return first.checked
        selectionProblem="选边画面不可用"
        val f=capture() ?: return null
        selectionProblem="两方选中背景对比不足"
        fun background(item:UiItem):Int {
            // Sample a margin around the OCR glyphs, so a tight OCR box
            // or heavy font cannot invert text and background luminance.
            val dx=minOf((item.nr-item.nl).coerceAtLeast(2)*3/4,abs(first.nx-second.nx)*2/5)
            val dy=(item.nb-item.nt).coerceAtLeast(3)*3/4
            val tones=IntArray(169) {
                val x=(item.nx+dx*(it%13-6)/6).coerceIn(0,999)*(f.w-1)/999
                val y=(item.ny+dy*(it/13-6)/6).coerceIn(0,999)*(f.h-1)/999
                f.tone(x,y)
            }
            tones.sort()
            return tones[tones.size/2]
        }
        val a=background(first)
        val b=background(second)
        if (abs(a-b)<42 || minOf(a,b)>145 || maxOf(a,b)<155) return null
        return a<b
    }
}
