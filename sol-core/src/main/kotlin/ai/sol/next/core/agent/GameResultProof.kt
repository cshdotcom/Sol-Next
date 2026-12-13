package ai.sol.next.core.agent

/** Restrict victory reports to corroborated on-screen end states; never trust a model summary. */
object GameResultProof {
    enum class Outcome { WON, LOST, DRAW, UNCONFIRMED }
    private val goal = Regex("""赢得|取胜|取得胜利|赢一|打赢|通关|勝利|勝つ|이겨|胜利|(?:\b(?:win|beat|gagner|gana|vencer|gewinnen|vincere|победить)\b)""",RegexOption.IGNORE_CASE)
    private val game = Regex("""游戏|遊戲|对局|比赛|关卡|副本|game|match|level|partie|juego|Spiel|игр|ゲーム|게임""",RegexOption.IGNORE_CASE)
    fun wantsWin(text:String, detected:Boolean) = goal.containsMatchIn(text) && (detected || game.containsMatchIn(text))
    private val wins=setOf("胜利","勝利","战斗胜利","挑战成功","通关成功","闯关成功","你赢了","victory",
        "you win","you won","level complete","stage clear","victoire","vous avez gagné","victoria","sieg","vittoria",
        "vitória","победа","승리","クリア","فوز","انتصار","menang","chiến thắng","gewonnen","zwycięstwo","ชัยชนะ","zafer")
    private val losses=setOf("失败","失敗","战斗失败","挑战失败","败北","你输了","game over","defeat","you lose","you lost",
        "défaite","derrota","niederlage","sconfitta","поражение","敗北","패배","هزيمة","kalah")
    private val draws=setOf("平局","平手","和局","draw","tie","match nul","empate","引き分け","무승부","تعادل")
    private val blocked=Regex("""登录|重新连接|充值|购买|支付|网络异常|验证码|重试连接|sign in|disconnected|reconnect|purchase|payment|captcha""",RegexOption.IGNORE_CASE)
    private val edges=Regex("""^[\p{P}\p{S}\s]+|[\p{P}\p{S}\s]+$""")
    fun classify(labels:List<String>):Outcome {
        val texts=labels.map { it.trim().lowercase().replace(edges,"") }
        if(texts.any { blocked.containsMatchIn(it) }) return Outcome.UNCONFIRMED
        val hit=texts.mapNotNull { when(it) {
            in wins -> Outcome.WON
            in losses -> Outcome.LOST
            in draws -> Outcome.DRAW
            else -> null
        }}.toSet()
        return hit.singleOrNull() ?: Outcome.UNCONFIRMED
    }
    fun screen(frame:UiSnapshot?):Outcome {
        if(frame==null || frame.pkg.isBlank() || frame.imeVisible) return Outcome.UNCONFIRMED
        val labels=frame.elements.filter { !it.editable && it.bounds.isValid }.map { it.label } +
            frame.ocrSummary.lineSequence().take(64).map { it.removePrefix("[OCR]").trim() }.toList()
        return classify(labels)
    }
    fun corroborate(a:UiSnapshot?,b:UiSnapshot?):Outcome {
        if(a==null || b==null || a.snapshotId==b.snapshotId || a.displayId!=b.displayId || a.pkg!=b.pkg ||
            a.widthPx!=b.widthPx || a.heightPx!=b.heightPx) return Outcome.UNCONFIRMED
        val first=screen(a)
        return if(first==screen(b)) first else Outcome.UNCONFIRMED
    }
}
