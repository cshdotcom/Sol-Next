/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.core.agent

import java.util.Locale
import kotlin.math.abs

/**
 * 7 universal mobile game genres — zero single-game crutches, automatically classified from
 * live OCR HUD cues, package metadata, user intent, and surface topology.
 */
enum class SolGameGenre(val code: String, val labelZh: String) {
    MMORPG_TURN_BASED("mmorpg_turn_based", "MMORPG/回合制"),
    MOBA_ARENA("moba_arena", "MOBA/竞技场"),
    ARPG_3D_SANDBOX("arpg_3d_sandbox", "3D动作RPG/沙盒"),
    FPS_SHOOTER("fps_shooter", "FPS/射击"),
    AUTO_CHESS_CARD_SLG("auto_chess_card_slg", "自走棋/卡牌/策略SLG"),
    CASUAL_MATCH_RUNNER_RHYTHM("casual_match_runner_rhythm", "休闲益智/三消/跑酷/音游"),
    MINI_PROGRAM_H5_GENERIC("mini_program_h5", "小程序/网页H5游戏"),
}

/**
 * 3-state perceptual motion & stall state for game canvases:
 * - [ACTIVE_MOTION]: pixels (`dHashHamming >= 2`), OCR, or UI diff actively evolving -> real progress!
 * - [WAIT_SETTLING]: deliberate calm `wait(300..6000ms)` turn during auto-pathing/battle -> zero stall penalty!
 * - [TRUE_FROZEN_SURFACE]: identical non-empty dHash (`<= 1` bit) + unchanged OCR across `>= 3` frozen turns
 *   after `>= 2` distinct tap zones -> wake/rebuild VirtualDisplay surface & escalate reasoning!
 */
enum class GameMotionState {
    ACTIVE_MOTION,
    WAIT_SETTLING,
    TRUE_FROZEN_SURFACE,
}

/**
 * **Sol Universal Any-Game AI Brain Engine (`SolGameBrainEngine`)**
 *
 * Engine-agnostic, 7-genre tactical brain powering uninterrupted 2-hour+ game sessions across:
 *  - Native Android games (Unity / Cocos / Unreal / Godot / OpenGL / Vulkan),
 *  - Brand-new unlisted indie & overseas games (detected via OS metadata + canvas topology + frame flux),
 *  - WeChat / Douyin / QQ / Alipay mini-games (portrait & landscape),
 *  - Browser HTML5 / WebGL games.
 */
object SolGameBrainEngine {

    data class GameDetectionResult(
        val isGame: Boolean,
        val matchedSignals: List<String>,
        val surfaceKind: UiSnapshot.UiSurfaceKind,
        val genre: SolGameGenre,
    )

    data class MotionEvaluation(
        val state: GameMotionState,
        val pixelHamming: Int,
        val madeProgress: Boolean,
        val incrementStallStreak: Boolean,
        val shouldRecoverVirtualDisplay: Boolean,
        val shouldEscalateReasoning: Boolean,
        val coachHint: String = "",
    )

    private val MMORPG_PKG_RE = Regex(
        "(gbits|leiting|wendao|netease\\.my|netease\\.dhxy|netease\\.onmyoji|netease\\.nshm|netease\\.mhxy|mihoyo\\.hkrpg|starrail|fgo|fategrandorder|shenwu|duoyi|tlbb|zhuxian|jx3|seayoo|wanmei|pwrd|ztgame|shandagames|lineagem|blackdesert|diablo)",
        RegexOption.IGNORE_CASE,
    )
    private val MOBA_PKG_RE = Regex(
        "(tmgp\\.sgame|lolm|wildrift|brawlstars|supercell\\.laser|mobile\\.legends|mlbb|netease\\.moba|pinganjing|shuguang|honorofkings|dota|vainglory|pokemonunite)",
        RegexOption.IGNORE_CASE,
    )
    private val ARPG_SANDBOX_PKG_RE = Regex(
        "(yuanshen|genshin|kurogame|wuthering|mingchao|zzz|nap\\b|bh3|honkai3|minecraft|mojang|roblox|miniworld|terraria|naraka|yongjie|htgame|tof|sky\\.cn|netease\\.sky|dwrg|identityv)",
        RegexOption.IGNORE_CASE,
    )
    private val FPS_PKG_RE = Regex(
        "(pubgmhd|pubg|tencent\\.ig|codm|callofduty|cfmobile|cfm|hyxd|knivesout|standoff|deltaforce|sanjiaozhou|arenabreakout|anqutuwei|uamo|freefire|apex|valorant|natural_revenge)",
        RegexOption.IGNORE_CASE,
    )
    private val AUTO_CHESS_CARD_SLG_PKG_RE = Regex(
        "(jkchess|tft|hearthstone|blizzard\\.wtcg|sanguosha|clashroyale|clashofclans|supercell\\.clash|arknights|hypergryph|hlddz|happymj|qqgame|doudizhu|mahjong|majiang|guandan|poker|solitaire|sgzzlb|stzb|lilithgame|riseofkingdoms|slaythespire|marvelsnap|yugioh|chess|qqchess|cnchess|happychinesechess|chinesechess|lichess|droidfish)",
        RegexOption.IGNORE_CASE,
    )
    private val CASUAL_PKG_RE = Regex(
        "(happyelements|androidanimal|xiaoxiaole|candycrush|royalmatch|yanglegyang|subwaysurf|templerun|speedmobile|kart|asphalt|letsgo|party|eggparty|pvz|plantsvszombies|phigros|cytus|deemo|arcaea|piano|rhythm|2048|sudoku|minesweeper|tetris|ballsort|woodoku)",
        RegexOption.IGNORE_CASE,
    )

    private val MMORPG_CUE_RE = Regex(
        "(问道|师门|主线|支线|刷道|除暴|修山|修行|寻仙|自动寻路|寻路中|自动战斗|取消自动|回合制|道行|帮派|宠物|御魂|觉醒|御灵|召唤|副本|日常任务|梦幻西游|大话西游|神武|星穹铁道|崩铁|阴阳师|逆水寒|天龙八部|诛仙|fgo|mmorpg|auto[- ]?battle|auto[- ]?path|quest|npc|turn[- ]?based)",
        RegexOption.IGNORE_CASE,
    )
    private val MOBA_CUE_RE = Regex(
        "(王者荣耀|英雄联盟|荒野乱斗|决战平安京|回城|闪现|惩击|发育路|对抗路|中路|打野|推塔|补刀|水晶|五杀|超神|moba|arena|recall|flash|tower|turret|minion|brawl)",
        RegexOption.IGNORE_CASE,
    )
    private val ARPG_SANDBOX_CUE_RE = Regex(
        "(原神|鸣潮|绝区零|我的世界|minecraft|roblox|迷你世界|永劫无间|元素战技|元素爆发|传送锚点|体力槽|冲刺|攀爬|滑翔|建造|合成台|采矿|生存模式|arpg|sandbox|open[- ]?world|stamina|dodge|sprint|craft)",
        RegexOption.IGNORE_CASE,
    )
    private val FPS_CUE_RE = Regex(
        "(和平精英|吃鸡|暗区突围|三角洲|使命召唤|穿越火线|开镜|换弹|开火|跳伞|信号区|安全区|毒圈|淘汰|剩余人数|弹夹|步枪|狙击|fps|shooter|ammo|reload|scope|ads|crosshair|fire|drop zone)",
        RegexOption.IGNORE_CASE,
    )
    private val AUTO_CHESS_CARD_SLG_CUE_RE = Regex(
        "(金铲铲|云顶|炉石|三国杀|皇室战争|部落冲突|明日方舟|斗地主|麻将|掼蛋|楚河|汉界|漢界|悔棋|残局|将军|围棋|五子棋|棋盘实时视觉识别|出牌|不出|抢地主|叫地主|回合结束|刷新商店|升人口|备战席|海克斯|强化符文|法力值|部署|干员|卡组|选牌|auto[- ]?chess|end turn|mana|elixir|deploy|deck|hand|card)",
        RegexOption.IGNORE_CASE,
    )
    private val CASUAL_CUE_RE = Regex(
        "(消消乐|羊了个羊|地铁跑酷|蛋仔|植物大战僵尸|音游|节奏|跑酷|飞车|连连看|俄罗斯方块|数独|扫雷|剩余步数|步数|过关|得分|连击|氮气|漂移|combo|perfect|great|moves|score|match[- ]?3|runner|rhythm|puzzle|level\\s*\\d+)",
        RegexOption.IGNORE_CASE,
    )

    private val GAME_ENGINE_CLASS_RE = Regex(
        "(unity|cocos|ue4|unreal|godot|gcanvas|glsurfaceview|surfaceview|textureview|webgl)",
        RegexOption.IGNORE_CASE,
    )

    private val GAME_OCR_COORD_REGEX = Regex(
        """["“]([^"”\n]{1,32})["”]\s*@\s*\((\d{1,3})\s*,\s*(\d{1,3})\)""",
    )

    /**
     * 5-signal engine-agnostic universal game auto-detector:
     * S1 OS Metadata (`osDeclaredGame`), S2 Structural Canvas Topology (`>= 70%` canvas + `<= 3` clickable),
     * S3 Mini-Program / WebGL host, S4 Continuous Frame Flux, S5 Package / OCR / Intent cues.
     */
    fun detectGameSignals(snapshot: UiSnapshot, intent: String = ""): GameDetectionResult {
        val signals = mutableListOf<String>()
        val lowPkg = snapshot.pkg.lowercase(Locale.ROOT)
        val lowAct = snapshot.activity.lowercase(Locale.ROOT)
        val nativeElems = snapshot.elements.filter { !it.fromOcr }
        val clickableNative = nativeElems.count { it.clickable || it.editable }

        if (snapshot.osDeclaredGame) signals += "S1_OS_CATEGORY_GAME"
        val hasLargeCanvas = nativeElems.any { el ->
            el.bounds.area >= 700_000 && GAME_ENGINE_CLASS_RE.containsMatchIn(el.className)
        }
        if (snapshot.focusedInput == null && clickableNative <= 3 && (hasLargeCanvas || (nativeElems.isEmpty() && snapshot.isLandscape))) {
            signals += "S2_CANVAS_TOPOLOGY"
        }
        if (snapshot.gameSurfaceKind == UiSnapshot.GameSurfaceKind.MINI_PROGRAM_GAME ||
            snapshot.gameSurfaceKind == UiSnapshot.GameSurfaceKind.WEB_H5_GAME ||
            lowAct.contains("minigame") || lowAct.contains("wagame")
        ) {
            signals += "S3_MINI_PROGRAM_OR_WEBGL"
        }
        if (snapshot.hasContinuousFrameFlux && snapshot.focusedInput == null && clickableNative <= 3) {
            signals += "S4_CONTINUOUS_FRAME_FLUX"
        }
        if (UiSnapshot.isGamePackage(lowPkg) ||
            (snapshot.ocrSummary.isNotBlank() && hasStrongGameOcrCues(snapshot.ocrSummary))
        ) {
            signals += "S5_PKG_OR_OCR_CUES"
        }

        val surface = snapshot.surfaceKind
        val isGame = snapshot.isGameOrCanvas
        val genre = classifyGenre(
            pkg = snapshot.pkg,
            intent = intent,
            ocrSummary = snapshot.ocrSummary,
            surfaceKind = snapshot.gameSurfaceKind,
        )
        return GameDetectionResult(
            isGame = isGame,
            matchedSignals = signals,
            surfaceKind = surface,
            genre = genre,
        )
    }

    private fun hasStrongGameOcrCues(ocr: String): Boolean =
        MMORPG_CUE_RE.containsMatchIn(ocr) ||
            MOBA_CUE_RE.containsMatchIn(ocr) ||
            ARPG_SANDBOX_CUE_RE.containsMatchIn(ocr) ||
            FPS_CUE_RE.containsMatchIn(ocr) ||
            AUTO_CHESS_CARD_SLG_CUE_RE.containsMatchIn(ocr) ||
            CASUAL_CUE_RE.containsMatchIn(ocr)

    /**
     * Deterministic multi-signal genre classifier:
     * Priority: (1) Live OCR HUD cues -> (2) Package hints -> (3) User intent cues -> (4) Surface fallback.
     */
    fun classifyGenre(
        pkg: String,
        intent: String = "",
        ocrSummary: String = "",
        surfaceKind: UiSnapshot.GameSurfaceKind = UiSnapshot.GameSurfaceKind.NONE,
    ): SolGameGenre {
        val lowPkg = pkg.trim().lowercase(Locale.ROOT)
        if (ocrSummary.isNotBlank()) {
            when {
                FPS_CUE_RE.containsMatchIn(ocrSummary) -> return SolGameGenre.FPS_SHOOTER
                MMORPG_CUE_RE.containsMatchIn(ocrSummary) -> return SolGameGenre.MMORPG_TURN_BASED
                AUTO_CHESS_CARD_SLG_CUE_RE.containsMatchIn(ocrSummary) -> return SolGameGenre.AUTO_CHESS_CARD_SLG
                MOBA_CUE_RE.containsMatchIn(ocrSummary) -> return SolGameGenre.MOBA_ARENA
                ARPG_SANDBOX_CUE_RE.containsMatchIn(ocrSummary) -> return SolGameGenre.ARPG_3D_SANDBOX
                CASUAL_CUE_RE.containsMatchIn(ocrSummary) -> return SolGameGenre.CASUAL_MATCH_RUNNER_RHYTHM
            }
        }
        if (lowPkg.isNotEmpty()) {
            when {
                FPS_PKG_RE.containsMatchIn(lowPkg) -> return SolGameGenre.FPS_SHOOTER
                MMORPG_PKG_RE.containsMatchIn(lowPkg) -> return SolGameGenre.MMORPG_TURN_BASED
                AUTO_CHESS_CARD_SLG_PKG_RE.containsMatchIn(lowPkg) -> return SolGameGenre.AUTO_CHESS_CARD_SLG
                MOBA_PKG_RE.containsMatchIn(lowPkg) -> return SolGameGenre.MOBA_ARENA
                ARPG_SANDBOX_PKG_RE.containsMatchIn(lowPkg) -> return SolGameGenre.ARPG_3D_SANDBOX
                CASUAL_PKG_RE.containsMatchIn(lowPkg) -> return SolGameGenre.CASUAL_MATCH_RUNNER_RHYTHM
            }
        }
        if (intent.isNotBlank()) {
            when {
                FPS_CUE_RE.containsMatchIn(intent) -> return SolGameGenre.FPS_SHOOTER
                MMORPG_CUE_RE.containsMatchIn(intent) -> return SolGameGenre.MMORPG_TURN_BASED
                AUTO_CHESS_CARD_SLG_CUE_RE.containsMatchIn(intent) -> return SolGameGenre.AUTO_CHESS_CARD_SLG
                MOBA_CUE_RE.containsMatchIn(intent) -> return SolGameGenre.MOBA_ARENA
                ARPG_SANDBOX_CUE_RE.containsMatchIn(intent) -> return SolGameGenre.ARPG_3D_SANDBOX
                CASUAL_CUE_RE.containsMatchIn(intent) -> return SolGameGenre.CASUAL_MATCH_RUNNER_RHYTHM
            }
        }
        if (surfaceKind == UiSnapshot.GameSurfaceKind.MINI_PROGRAM_GAME ||
            surfaceKind == UiSnapshot.GameSurfaceKind.WEB_H5_GAME
        ) {
            return SolGameGenre.MINI_PROGRAM_H5_GENERIC
        }
        return SolGameGenre.CASUAL_MATCH_RUNNER_RHYTHM
    }

    /**
     * Ultra-compact (< 160 tokens each) genre-specific first-principles tactical playbooks.
     * Injected ONLY during active game sessions (0 tokens on non-game tasks!).
     */
    fun buildGenrePlaybook(
        genre: SolGameGenre,
        surfaceKind: UiSnapshot.GameSurfaceKind = UiSnapshot.GameSurfaceKind.NONE,
    ): String {
        val core = when (genre) {
            SolGameGenre.MMORPG_TURN_BASED -> """
                [⚔️ 游戏精通脑 · MMORPG/回合制（会玩+玩得好）]
                1. **先清弹窗绝不氪金**：优先关公告/活动弹窗（点 `×`/`关闭`/`跳过`，免费福利可点 `免费领取`）；严禁点击 `首充/充值/元宝/点券/月卡/特惠礼包/¥价格`！
                2. **高收益任务与战力闭环**：优先推进主线/师门/除暴/日常高经验任务；见背包/装备/技能/宠物红点顺手一键穿戴高战力装备与升级技能，战力稳步滚雪球。
                3. **回合战斗最优解**：进战先点 `自动战斗`（若需手操则先集火残血/高威胁怪，残血优先补血/防御）；见 `自动寻路中` 或战斗动画调 `ui_navigate(action="wait", duration_ms=2600)` 冷静观战绝不狂点！
                4. **对话速通与脱困**：NPC对话用 `ui_gesture(kind="rapid_tap", count=4, interval_ms=110)` 再点 `接取/领取/装备`；原地卡住重击任务栏或 `joystick_move` 脱困。
            """.trimIndent()

            SolGameGenre.MOBA_ARENA -> """
                [🏟️ 游戏精通脑 · MOBA/竞技场（会玩+玩得好）]
                1. **大厅速配**：依次点 `开始匹配`/`确认`/`选英雄`/`锁定`；严禁误触皮肤/点券/战令充值。
                2. **经济推塔与保命法则**：优先清兵吃经济→推塔→控龙，右侧装备亮起立刻秒买；血量偏低及时点 `恢复`/`回城` 绝不盲目送头。
                3. **实时微操接管**：进局优先调 `realtime_play(app, genre="moba_arpg", duration_ms=60000)` 走A+连招；手动微操用双指 `multi_touch` 边走边放技能、单向走位用 `joystick_move`。
            """.trimIndent()

            SolGameGenre.ARPG_3D_SANDBOX -> """
                [🌍 游戏精通脑 · 3D动作RPG/沙盒（会玩+玩得好）]
                1. **移动视角与闪避循环**：左手 `joystick_move` 走位 + 右手 `camera_pan` 锁敌；先手元素技能/大招→普攻连招→见红圈/攻击前摇优先点闪避保血！
                2. **连招与蓄力**：持续战斗优先 `realtime_play(app, genre="moba_arpg")` 或 `multi_touch`；蓄力/挖矿用 `hold`。
                3. **交互与防氪**：靠近宝箱/锚点/NPC点右侧交互键，剧情用 `rapid_tap` 跳过；绝不点抽卡充值。
            """.trimIndent()

            SolGameGenre.FPS_SHOOTER -> """
                [🎯 游戏精通脑 · FPS/射击（会玩+玩得好）]
                1. **战前就位与安全区**：完成 `开始匹配`/`准备`/`跳伞`；时刻关注毒圈提前向安全区中心转移，严禁触碰军需/点券充值。
                2. **实时视觉伺服主控**：交火优先调 `realtime_play(app, genre="fps", duration_ms=90000, strafe=true)` 移动压枪射击。
                3. **生存微操**：残弹立刻换弹、残血找掩体打药；转视角用 `camera_pan`，跑毒用 `joystick_move`。
            """.trimIndent()

            SolGameGenre.AUTO_CHESS_CARD_SLG -> """
                [♟️ 游戏精通脑 · 棋牌/对弈/自走棋/卡牌]
                1. **开局清障**：关活动弹窗（`×`/`关闭`），严禁触碰充值！点 `开始` 无推进先查下方协议勾选框。
                2. **斗地主**：有双王/多`2`/炸弹再叫分加倍；后手可点 `提示` 核对不拆炸弹后 `出牌`，见 `要不起` 秒点 `不出`；托管先点 `取消托管`。
                3. **棋盘对弈**：快照含 `【棋盘实时视觉识别】` 时，已标定交叉点、双色棋子与合法推荐走法，严禁盲点棋盘中心——直接按精确坐标 `ui_tap_sequence([选子,落子])` 后 `wait(1800)` 等对手应招。
                4. **自走棋**：金铲铲调 `jcc_skill_plan`；拖牌用 `hold_drag`；动画期冷静 `wait(1800)`。
            """.trimIndent()

            SolGameGenre.CASUAL_MATCH_RUNNER_RHYTHM -> """
                [🧩 游戏精通脑 · 休闲益智/三消/跑酷/音游（会玩+玩得好）]
                1. **三消/益智高分法则**：优先合成 4连/5连/T字/L字特效炸弹；优先消除**棋盘底部**触发自然连锁掉落，优先清理任务目标障碍物（冰块/木箱）！相邻交换用 `drag(duration_ms=220)`，多格连线用 `path_drag`，多块点选用 `ui_tap_sequence`。
                2. **跑酷/音游毫秒引擎**：实时跑酷调 `realtime_play(genre="arcade_runner")`；音游调 `realtime_play(genre="tap_rhythm")`；蓄力跳用 `hold`。
                3. **动画与防氪**：连锁消除期 `wait(1500)`；复活/买步数充值弹窗直接点 `关闭`/`×` 绝不付费！
            """.trimIndent()

            SolGameGenre.MINI_PROGRAM_H5_GENERIC -> """
                [🕹️ 游戏精通脑 · 小程序/网页H5画布（会玩+玩得好）]
                1. **防误退与授权边界**：微信/抖音小程序严禁误点右上角宿主胶囊（竖屏 `x>795,y<120`；横屏 `x>875,y<135`）；网页游戏忽略顶栏 `y<145`。首次进小游戏先勾选「已阅读并同意」再点 `允许`/`同意`。
                2. **开局防卡与广告**：激励/插屏广告等倒计时归零再点 `×`；点 `开始游戏`/`经典模式` 若 2 次无推进立刻排查协议框/遮挡弹窗或坐标微调，绝不原地连点。
                3. **全局操控**：多步选牌/连点用 `ui_tap_sequence`/`rapid_tap`，拖拽用 `drag`/`hold_drag`/`path_drag`，摇杆用 `joystick_move`，对手回合/动画用 `wait`；绝不触发内购支付。
            """.trimIndent()
        }
        val boundaryNote = when (surfaceKind) {
            UiSnapshot.GameSurfaceKind.MINI_PROGRAM_GAME ->
                if (genre != SolGameGenre.MINI_PROGRAM_H5_GENERIC) "\n- 小程序边界：勿点右上角宿主胶囊（竖屏 x>795,y<120；横屏 x>875,y<135）。" else ""
            UiSnapshot.GameSurfaceKind.WEB_H5_GAME ->
                if (genre != SolGameGenre.MINI_PROGRAM_H5_GENERIC) "\n- 网页边界：忽略浏览器地址栏 y<145，操作落在画布区内。" else ""
            else -> ""
        }
        return core + boundaryNote
    }

    /** Computes 64-bit hex dHash Hamming distance; returns `-1` if either hash is blank or invalid. */
    fun dHashHamming(hexA: String, hexB: String): Int {
        val a = hexA.trim().takeLast(16).toULongOrNull(16) ?: return -1
        val b = hexB.trim().takeLast(16).toULongOrNull(16) ?: return -1
        return (a xor b).countOneBits()
    }

    /**
     * 3-state perceptual motion & stall classifier for game canvases.
     * Fixes blank `frameDHash` false-stall regressions, tolerates calm `wait` turns during auto-pathing/battle,
     * and detects genuinely frozen VirtualDisplay surfaces after `>= 3` frozen turns across `>= 2` distinct tap zones.
     */
    fun classifyMotion(
        before: UiSnapshot?,
        after: UiSnapshot,
        diff: UiStateDiff,
        execOk: Boolean,
        isWaitTurn: Boolean,
        consecutiveGameWaits: Int,
        consecutiveFrozenTurns: Int,
        distinctFrozenTapCount: Int,
        currentGameStallStreak: Int,
        surfaceRecoveriesInEpisode: Int,
    ): MotionEvaluation {
        val hamming = if (before != null) dHashHamming(before.frameDHash, after.frameDHash) else -1
        val normBeforeOcr = before?.ocrSummary?.replace(Regex("\\s+"), " ")?.trim().orEmpty()
        val normAfterOcr = after.ocrSummary.replace(Regex("\\s+"), " ").trim()
        val ocrChanged = before != null && normBeforeOcr != normAfterOcr

        // 1. Deliberate calm wait during battle / auto-pathing / loading
        if (isWaitTurn && execOk) {
            if (hamming >= 2 || ocrChanged || diff.pkgChanged || diff.activityChanged) {
                return MotionEvaluation(
                    state = GameMotionState.ACTIVE_MOTION,
                    pixelHamming = hamming,
                    madeProgress = true,
                    incrementStallStreak = false,
                    shouldRecoverVirtualDisplay = false,
                    shouldEscalateReasoning = false,
                )
            }
            if (consecutiveGameWaits <= 3) {
                return MotionEvaluation(
                    state = GameMotionState.WAIT_SETTLING,
                    pixelHamming = hamming,
                    madeProgress = true,
                    incrementStallStreak = false,
                    shouldRecoverVirtualDisplay = false,
                    shouldEscalateReasoning = false,
                )
            }
            return MotionEvaluation(
                state = GameMotionState.TRUE_FROZEN_SURFACE,
                pixelHamming = hamming,
                madeProgress = false,
                incrementStallStreak = true,
                shouldRecoverVirtualDisplay = false,
                shouldEscalateReasoning = true,
                coachHint = "[游戏防停滞] 已连续等待 ${consecutiveGameWaits} 轮且画面静止，请停止继续 wait，检查是否需要点击任务栏/对话框/关闭弹窗 `×` 或使用 `joystick_move`！",
            )
        }

        // 2. Active visual / OCR / activity motion -> genuine progress (even with 0 A11y elements!)
        val activeVisualDelta = hamming >= 2 || ocrChanged || diff.pkgChanged || diff.activityChanged ||
            (diff.changed && hamming != 0 && hamming != 1)
        if (execOk && (activeVisualDelta || (hamming < 0 && !ocrChanged && diff.changed))) {
            return MotionEvaluation(
                state = GameMotionState.ACTIVE_MOTION,
                pixelHamming = hamming,
                madeProgress = true,
                incrementStallStreak = false,
                shouldRecoverVirtualDisplay = false,
                shouldEscalateReasoning = false,
            )
        }

        // Hash validity guard: blank dHash (`hamming < 0`) MUST NOT trigger false frozen-surface abort when execOk!
        if (execOk && hamming < 0 && !ocrChanged) {
            return MotionEvaluation(
                state = GameMotionState.ACTIVE_MOTION,
                pixelHamming = -1,
                madeProgress = true,
                incrementStallStreak = false,
                shouldRecoverVirtualDisplay = false,
                shouldEscalateReasoning = false,
            )
        }

        // 3. Frozen or failed game frame (`hamming in 0..1 && !ocrChanged` OR `!execOk`)
        val nextFrozen = consecutiveFrozenTurns + 1
        val nextStall = currentGameStallStreak + 1
        val trueFrozenSurface = hamming in 0..1 && !ocrChanged && nextFrozen >= 3 && distinctFrozenTapCount >= 2
        val triggerVdWake = trueFrozenSurface && surfaceRecoveriesInEpisode < 3 && (nextFrozen % 3 == 0)
        val coach = when {
            triggerVdWake ->
                "[游戏虚拟屏表面自愈] 连续 $nextFrozen 轮不同坐标操作后像素无变化，已自动唤醒虚拟屏渲染表面并升级深度视觉推理；请重新核对最新画面与 [OCR] 坐标！"
            nextStall >= 2 && nextStall % 2 == 0 ->
                "[游戏防停滞恢复] 连续 $nextStall 轮游戏画面无明显变化。请检查高清截图是否存在遮挡弹窗/广告/`×` 关闭键，或改用 `ui_inspect(mode=\"region\", ...)` / `[OCR]` 精确坐标 / 任务栏重击 / `joystick_move` 突破！"
            else -> ""
        }
        return MotionEvaluation(
            state = if (trueFrozenSurface) GameMotionState.TRUE_FROZEN_SURFACE else GameMotionState.WAIT_SETTLING,
            pixelHamming = hamming,
            madeProgress = false,
            incrementStallStreak = true,
            shouldRecoverVirtualDisplay = triggerVdWake,
            shouldEscalateReasoning = trueFrozenSurface || nextStall >= 2,
            coachHint = coach,
        )
    }

    /**
     * Resolves the closest game OCR button label underneath normalized canvas coordinate `(x, y)`
     * within a 58-unit radius (~5.8% screen span), closing the raw-coordinate anti-recharge blind spot!
     */
    fun resolveGameOcrLabelAtCoord(x: Int?, y: Int?, snap: UiSnapshot?): String {
        if (x == null || y == null || snap == null || snap.ocrSummary.isBlank()) return ""
        var bestLabel = ""
        var bestDistSq = 58 * 58
        GAME_OCR_COORD_REGEX.findAll(snap.ocrSummary).forEach { m ->
            val lbl = m.groupValues[1].trim()
            val ox = m.groupValues[2].toIntOrNull() ?: return@forEach
            val oy = m.groupValues[3].toIntOrNull() ?: return@forEach
            val dx = x - ox
            val dy = y - oy
            val d2 = dx * dx + dy * dy
            if (lbl.isNotEmpty() && d2 <= bestDistSq) {
                bestDistSq = d2
                bestLabel = lbl
            }
        }
        return bestLabel
    }

    /**
     * Compresses an older screenshot turn's bulky `[屏幕观测数据]` tail into a crisp 1-line textual
     * frame digest (`<= 160 chars`) when pruning Base64 images in long marathon sessions.
     *
     * **Zero-Amnesia Guard**: If [content] contains the user's goal header or task/instruction
     * contract, NEVER truncates or overwrites the goal section!
     */
    fun compactPrunedFrameMessageContent(content: String): String {
        val clean = content.trim()
        if (clean.length <= 180 || clean.startsWith("[历史帧已压缩]")) return clean
        val screenIdx = clean.indexOf("[屏幕观测数据")
        val header = if (screenIdx > 0) clean.substring(0, screenIdx).trim() else clean
        val isFrameHeader = header.startsWith("最新") ||
            header.startsWith("这是带") ||
            header.startsWith("上一步") ||
            header.startsWith("当前页面") ||
            header.startsWith("当前模型") ||
            header.startsWith("实时") ||
            header.startsWith("[屏幕观测数据") ||
            header.startsWith("SCREEN ")
        val hasGoalOrContract = clean.contains("[🎯 核心任务目标") ||
            clean.contains("[📌 严格指令遵循契约") ||
            clean.contains("[全球多语种舒适准则]") ||
            clean.contains("最终目标：") ||
            clean.contains("[任务目标") ||
            (screenIdx > 0 && !isFrameHeader)
        val ocrLine = Regex("""\[OCR\]\s*([^\n]{1,120})""").find(clean)?.groupValues?.getOrNull(1)?.trim().orEmpty()
        val pkgLine = Regex("""SCREEN\s+pkg=([^\s]+)(?:\s+act=([^\s]+))?""").find(clean)?.let { m ->
            val p = m.groupValues[1].substringAfterLast('.')
            val a = m.groupValues[2]
            if (a.isNotBlank()) "$p/$a" else p
        }.orEmpty()
        val summary = buildString {
            append("[历史帧已压缩] ")
            if (pkgLine.isNotBlank()) append(pkgLine).append(" · ")
            if (ocrLine.isNotBlank()) {
                append(ocrLine.take(96))
            } else {
                append(header.replace('\n', ' ').take(100))
            }
        }.take(160)
        if (hasGoalOrContract) {
            return if (screenIdx > 0) {
                val goalPrefix = clean.substring(0, screenIdx).trimEnd()
                "$goalPrefix\n\n$summary"
            } else {
                clean
            }
        }
        return summary
    }

    /** Quantizes `(x, y)` onto a 20-unit grid so slight jitter doesn't fake distinct tap locations. */
    fun quantizeTapZone(x: Int, y: Int): Pair<Int, Int> = (x.coerceIn(0, 999) / 20) to (y.coerceIn(0, 999) / 20)

    /** Resolves joystick push-to-rim target `(tx, ty)` from direction or angle_deg + radius. */
    fun computeJoystickRimTarget(
        cx: Int,
        cy: Int,
        direction: String,
        angleDeg: Double? = null,
        radius: Int = 110,
    ): Pair<Int, Int> {
        val r = radius.coerceIn(40, 240).toDouble()
        val rad = if (angleDeg != null && angleDeg.isFinite()) {
            Math.toRadians(angleDeg)
        } else {
            val deg = when (direction.trim().lowercase(Locale.ROOT)) {
                "right", "e", "east" -> 0.0
                "down_right", "se", "southeast" -> 45.0
                "down", "s", "south" -> 90.0
                "down_left", "sw", "southwest" -> 135.0
                "left", "w", "west" -> 180.0
                "up_left", "nw", "northwest" -> 225.0
                "up", "n", "north" -> 270.0
                "up_right", "ne", "northeast" -> 315.0
                else -> 0.0
            }
            Math.toRadians(deg)
        }
        val tx = (cx + kotlin.math.cos(rad) * r).toInt().coerceIn(10, 989)
        val ty = (cy + kotlin.math.sin(rad) * r).toInt().coerceIn(10, 989)
        return tx to ty
    }

    /** Resolves right-half 3D camera pan swipe `(x1,y1) -> (x2,y2)` cleanly. */
    fun computeCameraPanSegment(
        startX: Int?,
        startY: Int?,
        direction: String,
        distance: Int = 200,
    ): Pair<Pair<Int, Int>, Pair<Int, Int>> {
        val sx = (startX ?: 680).coerceIn(120, 880)
        val sy = (startY ?: 480).coerceIn(140, 840)
        val d = distance.coerceIn(60, 360)
        val (dx, dy) = when (direction.trim().lowercase(Locale.ROOT)) {
            "left" -> -d to 0
            "right" -> d to 0
            "up" -> 0 to -d
            "down" -> 0 to d
            "up_left" -> -(d * 7 / 10) to -(d * 7 / 10)
            "up_right" -> (d * 7 / 10) to -(d * 7 / 10)
            "down_left" -> -(d * 7 / 10) to (d * 7 / 10)
            "down_right" -> (d * 7 / 10) to (d * 7 / 10)
            else -> d to 0
        }
        val ex = (sx + dx).coerceIn(30, 969)
        val ey = (sy + dy).coerceIn(30, 969)
        return (sx to sy) to (ex to ey)
    }

    /**
     * Compact, O(1)-bounded `< 850`-char game state ledger for 2-hour+ uninterrupted marathon sessions.
     * Tracks active objective/quest, combat count, dismissed popups, LRU verified button coords,
     * and rolling 1-line frame digests with zero RAM growth.
     */
    class SolGameStateLedger(initialGenre: SolGameGenre = SolGameGenre.MINI_PROGRAM_H5_GENERIC) {
        var genre: SolGameGenre = initialGenre
        var currentObjective: String = ""
        val currentQuest: String get() = currentObjective
        var battleCount: Int = 0
            private set
        var inCombatNow: Boolean = false
            private set
        val lastDismissedPopups = ArrayDeque<String>() // max 8
        val lastSuccessfulButtonCoords = LinkedHashMap<String, Pair<Int, Int>>() // LRU max 12
        val recentFrameSummaries = ArrayDeque<String>() // max 10

        fun observeTurn(
            step: Int,
            actionDesc: String,
            tappedCoord: Pair<Int, Int>?,
            tappedLabel: String,
            afterSnap: UiSnapshot?,
            pixelHamming: Int,
        ) {
            val ocr = afterSnap?.ocrSummary.orEmpty()
            QUEST_EXTRACT_RE.find(ocr)?.groupValues?.getOrNull(1)?.trim()?.let { q ->
                if (q.length >= 3) currentObjective = q.take(36)
            }
            val combatNow = COMBAT_CUE_RE.containsMatchIn(ocr)
            if (combatNow && !inCombatNow) battleCount++
            inCombatNow = combatNow

            val cleanLbl = tappedLabel.trim().take(16)
            val confirmedVisualHit = pixelHamming >= 2 || pixelHamming < 0
            if (tappedCoord != null && cleanLbl.isNotBlank() && confirmedVisualHit) {
                if (POPUP_DISMISS_LABEL_RE.containsMatchIn(cleanLbl)) {
                    val entry = "$cleanLbl@(${tappedCoord.first},${tappedCoord.second})"
                    if (lastDismissedPopups.lastOrNull() != entry) {
                        lastDismissedPopups.addLast(entry)
                        while (lastDismissedPopups.size > 8) lastDismissedPopups.removeFirst()
                    }
                } else {
                    lastSuccessfulButtonCoords.remove(cleanLbl)
                    lastSuccessfulButtonCoords[cleanLbl] = tappedCoord
                    while (lastSuccessfulButtonCoords.size > 12) {
                        val oldest = lastSuccessfulButtonCoords.keys.firstOrNull() ?: break
                        lastSuccessfulButtonCoords.remove(oldest)
                    }
                }
            }

            val ocrPreview = ocr.replace("\n", " ")
                .replace("按钮精确坐标(0..999):", "")
                .trim()
                .take(64)
            val deltaTag = if (pixelHamming >= 0) "Δ=${pixelHamming}b" else "Δ=?"
            val line = "F$step[$deltaTag] ${actionDesc.take(22)} -> ${ocrPreview.ifBlank { "画布更新" }}"
            recentFrameSummaries.addLast(line)
            while (recentFrameSummaries.size > 10) recentFrameSummaries.removeFirst()
        }

        fun formatPinnedBlock(maxChars: Int = 850): String {
            if (currentObjective.isBlank() &&
                battleCount == 0 &&
                lastSuccessfulButtonCoords.isEmpty() &&
                lastDismissedPopups.isEmpty() &&
                recentFrameSummaries.isEmpty()
            ) {
                return ""
            }
            return buildString {
                appendLine("[🎮 游戏持久战局台账 · ${genre.labelZh} · 战斗×$battleCount${if (inCombatNow) " (战斗中)" else ""}]")
                if (currentObjective.isNotBlank()) appendLine("- 当前目标/任务: $currentObjective")
                if (lastSuccessfulButtonCoords.isNotEmpty()) {
                    val coords = lastSuccessfulButtonCoords.entries.toList().takeLast(8)
                        .joinToString(" | ") { (k, xy) -> "$k@(${xy.first},${xy.second})" }
                    appendLine("- 已验证坐标: $coords")
                }
                if (lastDismissedPopups.isNotEmpty()) {
                    appendLine("- 已关弹窗: ${lastDismissedPopups.takeLast(4).joinToString(", ")}")
                }
                if (recentFrameSummaries.isNotEmpty()) {
                    appendLine("- 近期压缩帧: ${recentFrameSummaries.takeLast(4).joinToString(" -> ")}")
                }
            }.trim().take(maxChars)
        }

        /** Zero-latency (<0.2ms, 0 LLM tokens) per-turn live phase & winning-move tactical cue generator. */
        fun inferLiveTacticalCue(genre: SolGameGenre, ocrSummary: String): String {
            if (ocrSummary.isBlank()) return ""
            return when {
                ocrSummary.contains("【棋盘实时视觉识别") ->
                    "♟️[局内战术·棋盘已精读] 棋盘交叉点、双色棋子与合法推荐走法已标定，直接按精确两步坐标调 ui_tap_sequence 选子+落子，严禁盲点棋盘中心！"
                IN_GAME_RECHARGE_TRAP_RE.containsMatchIn(ocrSummary) &&
                    Regex("""(关闭|跳过|×|✕|取消|暂不|以后再说)""").containsMatchIn(ocrSummary) ->
                    "🛡️[游戏防氪拦截] 当前画面含充值/付费礼包弹窗，严禁点击价格或购买，立刻点 `×`/`关闭`/`取消`！"
                Regex("""(取消托管|正在托管|托管中)""").containsMatchIn(ocrSummary) ->
                    "🎯[局内战术·退出托管] 当前处于系统托管，优先点击「取消托管」由你亲自掌控最优打法！"
                Regex("""(要不起)""").containsMatchIn(ocrSummary) ->
                    "🎯[局内战术·要不起] 当前无牌可压，直接点击「要不起/不出」保持手牌完整，勿浪费回合！"
                Regex("""(叫地主|抢地主)""").containsMatchIn(ocrSummary) ->
                    "🎯[局内战术·叫地主评估] 快速扫描底牌王/`2`/炸弹数量：强牌果断「叫/抢地主」，弱散牌选「不叫」稳守农民！"
                Regex("""(出牌)""").containsMatchIn(ocrSummary) && Regex("""(提示)""").containsMatchIn(ocrSummary) ->
                    "🎯[局内战术·己方出牌] 优先先点「提示」高亮最优合法牌型，核对不误拆炸弹/王炸后点「出牌」（或合并为 1 轮 ui_tap_sequence 防超时）！"
                Regex("""(加倍|超级加倍)""").containsMatchIn(ocrSummary) && Regex("""(不加倍)""").containsMatchIn(ocrSummary) ->
                    "🎯[局内战术·加倍评估] 手握双王/炸弹/绝对控制牌选「加倍」，普通牌选「不加倍」控制风险！"
                Regex("""(已阅读并同意|同意协议|用户协议|隐私保护指引)""").containsMatchIn(ocrSummary) ->
                    "🎯[局内战术·协议复选框] 检测到协议/隐私授权提示，先点击左侧勾选框再点「同意/允许/开始游戏」！"
                Regex("""(自动寻路|寻路中)""").containsMatchIn(ocrSummary) ->
                    "🎯[局内战术·自动寻路中] 角色正在移动，冷静 wait(2500ms) 等待抵达，切勿乱点打断寻路！"
                Regex("""(胜利|失败|平局|再来一局|继续挑战|Victory|Defeat|Play Again)""", RegexOption.IGNORE_CASE).containsMatchIn(ocrSummary) ->
                    "🎯[局内战术·对局结算] 本局已出结果，如需继续可点「再来一局/继续」，严禁误触复活/翻倍充值！"
                genre == SolGameGenre.CASUAL_MATCH_RUNNER_RHYTHM && Regex("""(剩余步数|步数|moves)""", RegexOption.IGNORE_CASE).containsMatchIn(ocrSummary) ->
                    "🎯[局内战术·三消高分] 优先造 4/5 连特效炸弹并从棋盘底部消除，触发连锁掉落最大化每步收益！"
                else -> ""
            }
        }

        fun isInGameRechargeTrap(labelOrText: String): Boolean =
            IN_GAME_RECHARGE_TRAP_RE.containsMatchIn(labelOrText)

        private val IN_GAME_RECHARGE_TRAP_RE = Regex(
            """(首充|立即充值|充值|购买钻石|购买元宝|购买点券|购买欢乐豆|特惠礼包|限时礼包|超值礼包|开通月卡|进阶战令|¥\s*\d+|\d+\s*元(?:购买|充值|领取|复活)|top.?up|buy\s+(?:gems|coins|diamonds))""",
            RegexOption.IGNORE_CASE,
        )

        companion object {
            private val QUEST_EXTRACT_RE = Regex(
                """((?:师门任务|主线|支线|除暴|修行|刷道|日常|任务|阶段|关卡|Stage|Quest|Mission)[^|"\n]{0,24})""",
                RegexOption.IGNORE_CASE,
            )
            private val COMBAT_CUE_RE = Regex(
                """(自动战斗|取消自动|回合|第\s*\d+\s*回合|防御|逃跑|技能冷却|战斗中|Auto\s*Battle|Turn\s*\d+)""",
                RegexOption.IGNORE_CASE,
            )
            private val POPUP_DISMISS_LABEL_RE = Regex(
                """(关闭|跳过|×|✕|✖|取消|以后再说|暂不|免费领取|我知道了|close|skip|dismiss)""",
                RegexOption.IGNORE_CASE,
            )
        }
    }
}
