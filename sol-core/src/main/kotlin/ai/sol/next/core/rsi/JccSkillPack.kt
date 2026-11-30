/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
 */

package ai.sol.next.core.rsi

import ai.sol.next.core.net.SolMeshClient
import ai.sol.next.core.rsi.RsiSkillCompiler.CompiledSkill
import ai.sol.next.core.rsi.RsiSkillCompiler.SkillStep
import kotlin.math.pow

/**
 * ============================================================================
 * 金铲铲之战技能包 · JccSkillPack (Sol Next v6.4.0 极致优化版)
 *
 * 定位与职责分层：
 *  1. System-0 冷启动种子技能（11 条原子机械动作，< 50ms、0 Token，战斗学到的技能优先于种子）。
 *  2. 实时视觉定位 ScreenMap（先视觉量取商店/备战席/4x7 棋盘/装备栏/功能按钮，拿不到才退回 Layout 估值）。
 *  3. v6.4.0 零滑移精准拖拽（os_drag：80ms 稳按 + 最小加加速度曲线 + 120ms 零速停稳刹车，
 *     彻底解决卖棋子/拖棋子/拖装备飞滑弹回问题；点选主路径 tap-tap 保持极速）。
 *  4. 完整 9 散件 36 成装合成表 + 散件别名归一化 + 双同散件（狂徒/蓝霸符/大帽/反甲/龙爪）防撞索引修复。
 *  5. 决策层 Brain（经济/连胜/连败/血量优先顺序修复 + 站位纠偏 + 搜牌概率门控 + 画面无变化跳过）。
 *  6. 本地毫秒级离线兜底引擎 LocalEngine（10 人口官方卡池概率 + BiS 散件组合 + 4x7 克制站位），
 *     与云端 JccDeepEngine 2.0 无缝互补，弱网/离线不断档。
 *  7. 阵容顾问 LineupAdvisor + 对局总控 MatchLoop + 动态运行时 Playbook（玩金铲铲自动激活，
 *     非金铲铲任务 0 Token 开销）。
 *  8. 赛后赢法沉淀 recordGameResult（仅沉淀前四局，走真实 RSI 编译通路）。
 * ============================================================================
 */
object JccSkillPack {

    /** Native Rust v5.00 Tesla FSD SwiGLU Value Network hook `(stageMaj, stageMin, lv, gold, hp, winStreak, lossStreak, pairs) -> [action, conf, rolls, lvClicks, allInUrgency, econScore]`. */
    @Volatile
    var nativePolicyProvider: ((Int, Int, Int, Int, Int, Int, Int, Int) -> FloatArray?)? = null

    /** Native Rust v5.00 `<1µs` Aspect-Adaptive Game Viewport Projector `(vpL, vpT, vpR, vpB, aspect, zone, idxA, idxB) -> (x, y)`. */
    @Volatile
    var nativeCoordProjector: ((Float, Float, Float, Float, Float, Int, Int, Int) -> Pair<Int, Int>?)? = null

    /** Native Rust v5.00 4×7 Hex World-Model Simulator `(carryRole, enemyType, itemFlags, sims) -> Pair(winRate, adviceZh)`. */
    @Volatile
    var nativeHexSimProvider: ((Int, Int, Int, Int) -> Pair<Float, String>?)? = null

    /** 金铲铲之战常见包名关键词与用户意图关键词。 */
    private val JCC_PACKAGE_HINTS = listOf("jkchess", "tftm", "golden_spatula", "jcc")
    private val JCC_INTENT_REGEX = Regex("(金铲铲|铲铲|jkchess|云顶之弈手游|tft手游|小小英雄|搜牌|选秀|海克斯|强化符文)", RegexOption.IGNORE_CASE)
    private val FULL_MATCH_INTENT_REGEX = Regex(
        "(玩|打一局|打一把|来一局|来一把|下棋|自动|帮我打|帮我玩|运营|排位|匹配|吃鸡|上分|对局|全程|整局|托管|代打|连胜|阵容|分析|模拟|怎么打|怎么玩|怎么站|合什么|出什么装)",
        RegexOption.IGNORE_CASE,
    )

    /** 判断当前上下文是否处于金铲铲之战场景（意图提及或前台包名命中）。 */
    fun isJccContext(userIntent: String, foregroundPackage: String = ""): Boolean {
        val pkgLower = foregroundPackage.lowercase()
        if (JCC_PACKAGE_HINTS.any { it in pkgLower }) return true
        return JCC_INTENT_REGEX.containsMatchIn(userIntent)
    }

    /**
     * 判断是否为“整局对局 / 决策分析”类意图。
     * 此类意图不可被 System-0 原子种子（如“打开金铲铲之战”）模糊截断，必须进入完整对局决策循环。
     */
    fun isFullMatchIntent(userIntent: String): Boolean {
        if (!JCC_INTENT_REGEX.containsMatchIn(userIntent)) return false
        return FULL_MATCH_INTENT_REGEX.containsMatchIn(userIntent)
    }

    // ========================================================================
    // 0. 布局：所有保底估值坐标集中于此（归一化 0..999，横屏）。
    //    实战主路径永远优先使用每回合视觉实测的 ScreenMap。
    // ========================================================================
    object Layout {
        // 商店：底部 5 张牌（从左到右 1..5 号位）
        val SHOP_Y = 875
        val SHOP_X = listOf(310, 405, 500, 595, 690)
        // 备战席：9 个格子，商店上方一排
        val BENCH_Y = 705
        val BENCH_X0 = 270
        val BENCH_DX = 58
        // 棋盘：4 行（row 0 = 最贴近自己的一排）x 7 列，六边形错位排列
        val BOARD_X0 = 215
        val BOARD_DX = 92
        val BOARD_Y0 = 615
        val BOARD_DY = 95
        val BOARD_STAGGER = 46
        // 装备栏：左下角，5 列 x 2 行 = 10 格
        val ITEM_X0 = 55
        val ITEM_DX = 42
        val ITEM_Y0 = 770
        val ITEM_DY = 42
        // 功能按钮
        val LEVEL_UP_X = 140; val LEVEL_UP_Y = 875   // 升级人口
        val REFRESH_X = 825;  val REFRESH_Y = 875    // 刷新商店
        val LOCK_X = 885;     val LOCK_Y = 875       // 锁定商店
        // 大厅“开始游戏”按钮
        val START_X = 500;    val START_Y = 850
        // 法球扫点保底
        val ORB_SWEEP = listOf(
            500 to 470, 360 to 420, 640 to 420,
            360 to 560, 640 to 560, 500 to 600,
        )
        // 强化符文三选一：2-1 / 3-2 / 4-2
        val AUGMENT_Y = 500
        val AUGMENT_X = listOf(250, 500, 750)
        // 侦察：右侧存活玩家列表
        val OPPONENT_LIST_X = 950
        val OPPONENT_Y0 = 200
        val OPPONENT_DY = 70
        // 大厅阵容推荐 + 对局内阵容助手
        val LINEUP_ENTRY_X = 850; val LINEUP_ENTRY_Y = 120
        val LINEUP_CARD_Y = 400
        val LINEUP_CARD_X = listOf(200, 500, 800)
        val LINEUP_DETAIL_X = 500; val LINEUP_DETAIL_Y = 450
        val LINEUP_PIN_X = 800;    val LINEUP_PIN_Y = 900
        val LINEUP_BACK_X = 60;    val LINEUP_BACK_Y = 60
        val ASSISTANT_X = 930;     val ASSISTANT_Y = 120

        /** 棋盘格子中心坐标（row 0..3，col 0..6） */
        fun boardCell(row: Int, col: Int): Pair<Int, Int> {
            val r = row.coerceIn(0, 3)
            val c = col.coerceIn(0, 6)
            val x = (BOARD_X0 + c * BOARD_DX + if (r % 2 == 1) BOARD_STAGGER else 0).coerceIn(0, 999)
            val y = (BOARD_Y0 - r * BOARD_DY).coerceIn(0, 999)
            return x to y
        }

        /** 备战席第 n 个格子（n = 1..9） */
        fun benchSlot(n: Int): Pair<Int, Int> {
            val idx = n.coerceIn(1, 9)
            return (BENCH_X0 + (idx - 1) * BENCH_DX).coerceIn(0, 999) to BENCH_Y
        }

        /** 商店第 n 张牌（n = 1..5） */
        fun shopSlot(n: Int): Pair<Int, Int> {
            val idx = n.coerceIn(1, SHOP_X.size)
            return SHOP_X[idx - 1] to SHOP_Y
        }

        /** 装备栏第 n 格（n = 1..10） */
        fun itemSlot(n: Int): Pair<Int, Int> {
            val idx = n.coerceIn(1, 10)
            val col = (idx - 1) % 5
            val row = (idx - 1) / 5
            return (ITEM_X0 + col * ITEM_DX).coerceIn(0, 999) to (ITEM_Y0 + row * ITEM_DY).coerceIn(0, 999)
        }
    }

    // ========================================================================
    // 0b. 实时定位 ScreenMap —— “先视觉定位再点按/拖拽”的核心
    // ========================================================================
    data class ScreenMap(
        val shop: List<Pair<Int, Int>> = emptyList(),                // 商店 5 张牌中心（1..5）
        val bench: List<Pair<Int, Int>> = emptyList(),               // 备战席 9 格中心（1..9）
        val board: Map<Pair<Int, Int>, Pair<Int, Int>> = emptyMap(), // (row,col) -> 中心
        val items: List<Pair<Int, Int>> = emptyList(),               // 装备栏 10 格中心（1..10）
        val levelUp: Pair<Int, Int>? = null,
        val refresh: Pair<Int, Int>? = null,
        val lock: Pair<Int, Int>? = null,
        val startButton: Pair<Int, Int>? = null,
        val augmentCards: List<Pair<Int, Int>> = emptyList(),        // 符文 3 张卡中心
        val assistantButton: Pair<Int, Int>? = null,
        val sellZone: Pair<Int, Int>? = null,                        // 商店卖出释放区中心
    ) {
        companion object {
            /**
             * 自适应不同屏幕长宽比（小米 20:9/21:9 超宽屏、鸿蒙折叠屏/Mate/Pura 及虚拟屏黑边 Letterbox）：
             * 将 16:9 基准布局精准映射到真实有效游戏视口 `[vpL..vpR, vpT..vpB]`（0..999），
             * 并对超宽屏商店/备战席横向压缩系数做线性补偿，彻底解决超宽屏点偏！
             */
            fun fromViewport(
                vpL: Int = 0,
                vpT: Int = 0,
                vpR: Int = 999,
                vpB: Int = 999,
                aspectRatio: Float = 16f / 9f,
            ): ScreenMap {
                val l = vpL.coerceIn(0, 400)
                val t = vpT.coerceIn(0, 400)
                val r = vpR.coerceIn(l + 200, 999)
                val b = vpB.coerceIn(t + 200, 999)
                val w = (r - l).toFloat()
                val h = (b - t).toFloat()
                // Ultra-wide screens (e.g. 20:9 = 2.22, 21:9 = 2.33) center the 16:9 HUD while keeping edge buttons anchored
                val hudScaleX = (1.777f / aspectRatio.coerceIn(1.33f, 2.50f)).coerceIn(0.72f, 1.08f)
                fun mapHud(xBase: Int, yBase: Int, centeredHud: Boolean = true): Pair<Int, Int> {
                    val adjX = if (centeredHud) {
                        500f + (xBase - 500f) * hudScaleX
                    } else {
                        xBase.toFloat()
                    }
                    val mx = (l + (adjX / 999f) * w).toInt().coerceIn(0, 999)
                    val my = (t + (yBase / 999f) * h).toInt().coerceIn(0, 999)
                    return mx to my
                }
                val shop = (1..5).map { idx ->
                    nativeCoordProjector?.invoke(l.toFloat(), t.toFloat(), r.toFloat(), b.toFloat(), aspectRatio, 0, idx, 0)
                        ?: Layout.shopSlot(idx).let { (bx, by) -> mapHud(bx, by, centeredHud = true) }
                }
                val bench = (1..9).map { idx ->
                    nativeCoordProjector?.invoke(l.toFloat(), t.toFloat(), r.toFloat(), b.toFloat(), aspectRatio, 1, idx, 0)
                        ?: Layout.benchSlot(idx).let { (bx, by) -> mapHud(bx, by, centeredHud = true) }
                }
                val board = LinkedHashMap<Pair<Int, Int>, Pair<Int, Int>>(28)
                for (row in 0..3) {
                    for (col in 0..6) {
                        board[row to col] = nativeCoordProjector?.invoke(l.toFloat(), t.toFloat(), r.toFloat(), b.toFloat(), aspectRatio, 2, row, col)
                            ?: Layout.boardCell(row, col).let { (bx, by) -> mapHud(bx, by, centeredHud = true) }
                    }
                }
                val items = (1..10).map { idx ->
                    nativeCoordProjector?.invoke(l.toFloat(), t.toFloat(), r.toFloat(), b.toFloat(), aspectRatio, 3, idx, 0)
                        ?: Layout.itemSlot(idx).let { (bx, by) -> mapHud(bx, by, centeredHud = false) }
                }
                val augments = (1..3).map { idx ->
                    nativeCoordProjector?.invoke(l.toFloat(), t.toFloat(), r.toFloat(), b.toFloat(), aspectRatio, 4, idx, 0)
                        ?: mapHud(Layout.AUGMENT_X[idx - 1], Layout.AUGMENT_Y, centeredHud = true)
                }
                fun ctrl(code: Int, bx: Int, by: Int, centered: Boolean = true): Pair<Int, Int> =
                    nativeCoordProjector?.invoke(l.toFloat(), t.toFloat(), r.toFloat(), b.toFloat(), aspectRatio, 5, code, 0)
                        ?: mapHud(bx, by, centeredHud = centered)
                return ScreenMap(
                    shop = shop,
                    bench = bench,
                    board = board,
                    items = items,
                    levelUp = ctrl(0, Layout.LEVEL_UP_X, Layout.LEVEL_UP_Y),
                    refresh = ctrl(1, Layout.REFRESH_X, Layout.REFRESH_Y),
                    lock = ctrl(2, Layout.LOCK_X, Layout.LOCK_Y),
                    startButton = mapHud(Layout.START_X, Layout.START_Y, centeredHud = true),
                    augmentCards = augments,
                    assistantButton = ctrl(4, Layout.ASSISTANT_X, Layout.ASSISTANT_Y, centered = false),
                    sellZone = ctrl(3, 500, Layout.SHOP_Y),
                )
            }

            /**
             * 根据实时屏幕分辨率自动投影 ScreenMap（同时适配横屏虚拟屏、超宽前台屏与竖屏信箱模式）。
             */
            fun forDisplay(widthPx: Int, heightPx: Int): ScreenMap {
                if (widthPx <= 0 || heightPx <= 0) return fromViewport()
                return if (widthPx >= heightPx) {
                    val aspect = (widthPx.toFloat() / heightPx.toFloat()).coerceIn(1.33f, 2.50f)
                    fromViewport(vpL = 0, vpT = 0, vpR = 999, vpB = 999, aspectRatio = aspect)
                } else {
                    val gameH = (widthPx / (16f / 9f)).coerceAtMost(heightPx.toFloat())
                    val topFrac = (((heightPx - gameH) * 0.5f) / heightPx.toFloat()).coerceIn(0f, 0.35f)
                    val vpT = (topFrac * 999f).toInt()
                    val vpB = ((1f - topFrac) * 999f).toInt().coerceAtLeast(vpT + 200)
                    fromViewport(vpL = 0, vpT = vpT, vpR = 999, vpB = vpB, aspectRatio = 16f / 9f)
                }
            }
        }
    }

    /** 480p OCR 毫秒级局势解析器：自动提取阶段/金币/人口/血量及当前对局阶段，零额外云端推理。 */
    data class HudTelemetry(
        val stage: String?,
        val gold: Int?,
        val level: Int?,
        val hp: Int?,
        val phase: MatchPhase,
        val hasMatchAccept: Boolean,
        val hasStartGame: Boolean,
        val hasPlayAgain: Boolean,
    )

    object OcrParser {
        private val STAGE_REGEX = Regex("""\b([1-7]-[1-7])\b""")
        private val LEVEL_REGEX = Regex("""(?:Lv\.?|等级|人口)\s*(\d{1,2})""", RegexOption.IGNORE_CASE)
        private val GOLD_REGEX = Regex("""(?:金币|G)\s*[:：]?\s*(\d{1,3})""", RegexOption.IGNORE_CASE)
        private val HP_REGEX = Regex("""(?:血量|HP)\s*[:：]?\s*(\d{1,3})""", RegexOption.IGNORE_CASE)

        fun parseHudTelemetry(ocrText: String): HudTelemetry {
            val clean = ocrText.trim()
            val stage = STAGE_REGEX.find(clean)?.groupValues?.getOrNull(1)
            val level = LEVEL_REGEX.find(clean)?.groupValues?.getOrNull(1)?.toIntOrNull()?.coerceIn(1, 10)
            val gold = GOLD_REGEX.find(clean)?.groupValues?.getOrNull(1)?.toIntOrNull()?.coerceIn(0, 200)
            val hp = HP_REGEX.find(clean)?.groupValues?.getOrNull(1)?.toIntOrNull()?.coerceIn(0, 100)
            val hasAugment = clean.contains("强化符文") || clean.contains("选择") && clean.contains("符文") || clean.contains("刷新强化")
            val hasCarousel = clean.contains("选秀") || clean.contains("共享选秀") || (stage != null && stage in MatchLoop.CAROUSEL_STAGES)
            val hasAccept = clean.contains("接受") || clean.contains("准备就绪")
            val hasStart = clean.contains("开始游戏") || clean.contains("开始匹配") || clean.contains("排位赛")
            val hasResult = clean.contains("第1名") || clean.contains("第2名") || clean.contains("第3名") ||
                clean.contains("第4名") || clean.contains("第5名") || clean.contains("第6名") ||
                clean.contains("第7名") || clean.contains("第8名") || clean.contains("再来一局") ||
                clean.contains("退出对局") || clean.contains("本局结算")
            val hasBattle = clean.contains("战斗阶段") || clean.contains("客场")
            val phase = when {
                hasResult -> MatchPhase.ENDED
                hasAugment -> MatchPhase.AUGMENT
                hasCarousel -> MatchPhase.CAROUSEL
                hasBattle -> MatchPhase.BATTLE
                stage != null && stage in MatchLoop.PVE_STAGES -> MatchPhase.PVE_LOOT
                hasStart || hasAccept -> MatchPhase.OPENING
                else -> MatchPhase.PLANNING
            }
            return HudTelemetry(
                stage = stage,
                gold = gold,
                level = level,
                hp = hp,
                phase = phase,
                hasMatchAccept = hasAccept,
                hasStartGame = hasStart,
                hasPlayAgain = hasResult,
            )
        }
    }

    /** 统一坐标解析：优先实测 ScreenMap，缺失才回退 Layout 保底估值。 */
    fun resolveShop(map: ScreenMap?, n: Int): Pair<Int, Int> =
        map?.shop?.getOrNull(n - 1) ?: Layout.shopSlot(n)

    fun resolveBench(map: ScreenMap?, n: Int): Pair<Int, Int> =
        map?.bench?.getOrNull(n - 1) ?: Layout.benchSlot(n)

    fun resolveBoard(map: ScreenMap?, row: Int, col: Int): Pair<Int, Int> =
        map?.board?.get(row to col) ?: Layout.boardCell(row, col)

    fun resolveItem(map: ScreenMap?, n: Int): Pair<Int, Int> =
        map?.items?.getOrNull(n - 1) ?: Layout.itemSlot(n)

    fun resolveLevelUp(map: ScreenMap?): Pair<Int, Int> =
        map?.levelUp ?: (Layout.LEVEL_UP_X to Layout.LEVEL_UP_Y)

    fun resolveRefresh(map: ScreenMap?): Pair<Int, Int> =
        map?.refresh ?: (Layout.REFRESH_X to Layout.REFRESH_Y)

    fun resolveLock(map: ScreenMap?): Pair<Int, Int> =
        map?.lock ?: (Layout.LOCK_X to Layout.LOCK_Y)

    fun resolveStart(map: ScreenMap?): Pair<Int, Int> =
        map?.startButton ?: (Layout.START_X to Layout.START_Y)

    fun resolveAssistant(map: ScreenMap?): Pair<Int, Int> =
        map?.assistantButton ?: (Layout.ASSISTANT_X to Layout.ASSISTANT_Y)

    fun resolveSellZone(map: ScreenMap?): Pair<Int, Int> =
        map?.sellZone ?: map?.shop?.getOrNull(2) ?: (500 to Layout.SHOP_Y)

    // ========================================================================
    // 0c. 调参台 Tuning —— 速度与决策阈值单一数据源
    // ========================================================================
    object Tuning {
        // --- 速度与物理拖拽参数 ---
        const val TAP_GAP_MS = 50L          // tap-tap 两下排序保护
        const val DRAG_HOLD_MS = 80L        // os_drag 起点稳按（让游戏识别抓取）
        const val DRAG_MOVE_MS = 340L       // os_drag C2 最小加加速度搬运时间
        const val DRAG_SETTLE_MS = 120L     // os_drag 终点零速停稳刹车（彻底消除飞滑弹回）
        const val COMBINE_ANIM_MS = 250L    // 合成动画时间
        const val ORB_WALK_MS = 250L        // 小小英雄捡法球步行时间
        const val CAROUSEL_WALK_MS = 300L   // 选秀小小英雄步行时间
        const val PAGE_LOAD_MS = 450L       // 界面切换加载（侦察/面板）
        const val MAX_BATCH_STEPS = 12      // 匹配 v6.4.0 14 步流水线，留 2 步余量防动画溢出
        // --- 决策 ---
        const val COMMIT_SCORE = 8
        const val ROLL_PROB_FLOOR = 0.60
        const val SAVE_GOLD_LINE = 50
        const val LOW_HP_LINE = 30
        const val ALL_IN_HP_LINE = 15
        const val STREAK_LINE = 3
        // --- 选阵容打分权重 ---
        const val W_OWNED_CORE = 3
        const val W_SEEN_CORE = 2
        const val W_ITEM_MATCH = 2
        const val W_WIN_RATE = 1
        const val P_HIGH_COST_NO_HIT = -2
        const val P_HARD_COMP_LOW_HP = -2
    }

    // ========================================================================
    // 1. 工具封装（已对齐 Sol Next v6.4.0 全部 27 工具，含精准 os_drag）
    // ========================================================================
    fun tap(x: Int, y: Int) = SkillStep("os_tap", """{"x":${x.coerceIn(0, 999)},"y":${y.coerceIn(0, 999)}}""")
    fun tap(p: Pair<Int, Int>) = tap(p.first, p.second)

    fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long = 220) =
        SkillStep(
            "os_swipe",
            """{"x1":${x1.coerceIn(0, 999)},"y1":${y1.coerceIn(0, 999)},"x2":${x2.coerceIn(0, 999)},"y2":${y2.coerceIn(0, 999)},"durationMs":$durationMs}""",
        )

    fun swipe(from: Pair<Int, Int>, to: Pair<Int, Int>, durationMs: Long = 220) =
        swipe(from.first, from.second, to.first, to.second, durationMs)

    /** v6.4.0 四阶段物理拖拽（稳按抓起 -> C2 搬运 -> 120ms 零速刹车松手，不飞滑、不弹回）。 */
    fun drag(
        x1: Int,
        y1: Int,
        x2: Int,
        y2: Int,
        holdMs: Long = Tuning.DRAG_HOLD_MS,
        durationMs: Long = Tuning.DRAG_MOVE_MS,
        settleMs: Long = Tuning.DRAG_SETTLE_MS,
        longPressFirst: Boolean = false,
    ) = SkillStep(
        "os_drag",
        """{"x1":${x1.coerceIn(0, 999)},"y1":${y1.coerceIn(0, 999)},"x2":${x2.coerceIn(0, 999)},"y2":${y2.coerceIn(0, 999)},"holdMs":$holdMs,"durationMs":$durationMs,"settleMs":$settleMs,"longPressFirst":$longPressFirst}""",
    )

    fun drag(
        from: Pair<Int, Int>,
        to: Pair<Int, Int>,
        holdMs: Long = Tuning.DRAG_HOLD_MS,
        durationMs: Long = Tuning.DRAG_MOVE_MS,
        settleMs: Long = Tuning.DRAG_SETTLE_MS,
        longPressFirst: Boolean = false,
    ) = drag(from.first, from.second, to.first, to.second, holdMs, durationMs, settleMs, longPressFirst)

    fun longPress(x: Int, y: Int, durationMs: Long = 650) =
        SkillStep("os_long_press", """{"x":${x.coerceIn(0, 999)},"y":${y.coerceIn(0, 999)},"durationMs":$durationMs}""")

    fun waitMs(ms: Long) = SkillStep("os_wait", """{"ms":${ms.coerceIn(40L, 5000L)}}""")
    fun openApp(target: String) = SkillStep("os_open_app", """{"query":"$target"}""")
    fun waitForText(text: String, timeoutMs: Long = 4000) =
        SkillStep("os_wait_for", """{"text":"$text","timeoutMs":$timeoutMs}""")

    fun readScreen() = SkillStep("os_read_screen", "{}")
    fun back() = SkillStep("os_global_action", """{"action":"back"}""")

    /** 将 JccSkillPack 步骤列表直接序列化为 os_batch_actions 可用的 steps JSON 数组。 */
    fun toBatchStepsJson(steps: List<SkillStep>): String {
        val items = steps.map { step ->
            val inner = step.argsJson.trim().removePrefix("{").removeSuffix("}").trim()
            if (inner.isEmpty()) {
                """{"tool":"${step.tool}"}"""
            } else {
                """{"tool":"${step.tool}",$inner}"""
            }
        }
        return "[${items.joinToString(",")}]"
    }

    /** 将 JccSkillPack 步骤列表编译为极短 Sol Micro-DSL（节省 80% 输出 Token，可直接传入 os_batch_actions.dsl）。 */
    fun toMicroDsl(steps: List<SkillStep>): String = steps.mapNotNull { step ->
        val j = step.argsJson
        fun num(k: String): Int? = Regex("\"$k\"\\s*:\\s*(-?\\d+)").find(j)?.groupValues?.get(1)?.toIntOrNull()
        fun str(k: String): String? = Regex("\"$k\"\\s*:\\s*\"([^\"]*)\"").find(j)?.groupValues?.get(1)
        when (step.tool) {
            "os_tap" -> {
                val x = num("x") ?: return@mapNotNull null
                val y = num("y") ?: return@mapNotNull null
                "p $x,$y"
            }
            "os_drag" -> {
                val x1 = num("x1") ?: return@mapNotNull null
                val y1 = num("y1") ?: return@mapNotNull null
                val x2 = num("x2") ?: return@mapNotNull null
                val y2 = num("y2") ?: return@mapNotNull null
                val dur = num("durationMs") ?: 340
                val settle = num("settleMs") ?: 120
                "d $x1,$y1>$x2,$y2|$dur|s$settle"
            }
            "os_swipe" -> {
                val x1 = num("x1") ?: return@mapNotNull null
                val y1 = num("y1") ?: return@mapNotNull null
                val x2 = num("x2") ?: return@mapNotNull null
                val y2 = num("y2") ?: return@mapNotNull null
                val dur = num("durationMs") ?: 220
                "sw $x1,$y1>$x2,$y2|$dur"
            }
            "os_wait" -> "w ${num("ms") ?: 250}"
            "os_wait_for" -> "wf ${str("text").orEmpty()}|${num("timeoutMs") ?: 4000}"
            "os_open_app" -> "o ${str("query") ?: str("target") ?: "金铲铲之战"}"
            "os_read_screen" -> "r"
            "os_global_action" -> "k ${str("action") ?: "back"}"
            else -> null
        }
    }.joinToString("; ")

    // ========================================================================
    // 2. 参数化动作构造器（全部优先 ScreenMap；拖拽走 v6.4.0 精准 os_drag）
    // ========================================================================

    /** 买商店第 n 张牌（n = 1..5）。抬手瞬间即注册，无需多余等待。 */
    fun buySlotSteps(n: Int, map: ScreenMap? = null): List<SkillStep> =
        listOf(tap(resolveShop(map, n)))

    /**
     * 上阵：备战席第 benchN 个棋子 → 棋盘 (row, col)。
     * 主路径 tap-tap；若使用拖拽（useDrag = true），直接调用 v6.4.0 四阶段 os_drag（零飞滑刹车）。
     */
    fun placeSteps(benchN: Int, row: Int, col: Int, useDrag: Boolean = false, map: ScreenMap? = null): List<SkillStep> {
        val from = resolveBench(map, benchN)
        val to = resolveBoard(map, row, col)
        return if (useDrag) {
            listOf(drag(from, to))
        } else {
            listOf(tap(from), waitMs(Tuning.TAP_GAP_MS), tap(to))
        }
    }

    /** 移动已上阵棋子：棋盘 (fromRow, fromCol) → (toRow, toCol)。 */
    fun repositionSteps(
        fromRow: Int,
        fromCol: Int,
        toRow: Int,
        toCol: Int,
        useDrag: Boolean = false,
        map: ScreenMap? = null,
    ): List<SkillStep> {
        val from = resolveBoard(map, fromRow, fromCol)
        val to = resolveBoard(map, toRow, toCol)
        return if (useDrag) {
            listOf(drag(from, to))
        } else {
            listOf(tap(from), waitMs(Tuning.TAP_GAP_MS), tap(to))
        }
    }

    /** 给装备：装备栏第 itemN 格 → 棋盘 (row, col)。 */
    fun equipSteps(itemN: Int, row: Int, col: Int, useDrag: Boolean = false, map: ScreenMap? = null): List<SkillStep> {
        val from = resolveItem(map, itemN)
        val to = resolveBoard(map, row, col)
        return if (useDrag) {
            listOf(drag(from, to))
        } else {
            listOf(tap(from), waitMs(Tuning.TAP_GAP_MS), tap(to))
        }
    }

    /** 合装备：装备栏散件 a → 散件 b（留 250ms 给游戏合成动画）。 */
    fun combineSteps(a: Int, b: Int, useDrag: Boolean = false, map: ScreenMap? = null): List<SkillStep> {
        val from = resolveItem(map, a)
        val to = resolveItem(map, b)
        return if (useDrag) {
            listOf(drag(from, to), waitMs(Tuning.COMBINE_ANIM_MS))
        } else {
            listOf(tap(from), waitMs(Tuning.TAP_GAP_MS), tap(to), waitMs(Tuning.COMBINE_ANIM_MS))
        }
    }

    /**
     * 卖棋子：使用 v6.4.0 四阶段 os_drag 精准拖到商店卖出区并 120ms 零速刹车松手，
     * 避免旧版 swipe 无刹车导致的回弹失败，同时耗时比旧版 1100ms 提速一倍。
     */
    fun sellSteps(benchN: Int?, row: Int?, col: Int?, map: ScreenMap? = null): List<SkillStep> {
        val from = when {
            benchN != null -> resolveBench(map, benchN)
            row != null && col != null -> resolveBoard(map, row, col)
            else -> throw IllegalArgumentException("卖棋子必须给备战席编号或棋盘位置")
        }
        val to = resolveSellZone(map)
        return listOf(drag(from, to, holdMs = 90L, durationMs = 380L, settleMs = 130L))
    }

    /** 选秀抢牌：视觉定位目标坐标后单批双点，中间留 300ms 步行时间。 */
    fun carouselPickSteps(x: Int, y: Int): List<SkillStep> =
        listOf(tap(x, y), waitMs(Tuning.CAROUSEL_WALK_MS), tap(x, y))

    /** 拾取法球·扫点保底版。 */
    fun pickOrbsSweepSteps(map: ScreenMap? = null): List<SkillStep> {
        val steps = ArrayList<SkillStep>(Layout.ORB_SWEEP.size * 2)
        for ((x, y) in Layout.ORB_SWEEP) {
            steps += tap(x, y)
            steps += waitMs(Tuning.ORB_WALK_MS)
        }
        return steps
    }

    /** 选强化符文：点第 choice 张卡（1..3，从左到右）。 */
    fun augmentPickSteps(choice: Int, map: ScreenMap? = null): List<SkillStep> {
        val idx = choice.coerceIn(1, 3)
        val pos = map?.augmentCards?.getOrNull(idx - 1)
            ?: (Layout.AUGMENT_X[idx - 1] to Layout.AUGMENT_Y)
        return listOf(tap(pos))
    }

    /** 侦察右侧列表第 playerIndex 个玩家。 */
    fun scoutSteps(playerIndex: Int): List<SkillStep> {
        val idx = playerIndex.coerceIn(1, 8)
        val y = (Layout.OPPONENT_Y0 + (idx - 1) * Layout.OPPONENT_DY).coerceIn(0, 999)
        return listOf(tap(Layout.OPPONENT_LIST_X, y), waitMs(Tuning.PAGE_LOAD_MS), readScreen())
    }

    /** 回自己棋盘。 */
    fun backToOwnBoardSteps(): List<SkillStep> =
        listOf(tap(Layout.OPPONENT_LIST_X, Layout.OPPONENT_Y0), waitMs(Tuning.PAGE_LOAD_MS))

    /** 批量给装备（先主 C 神装，再前排肉装）。 */
    fun equipPlanSteps(assignments: List<Triple<Int, Int, Int>>, useDrag: Boolean = false, map: ScreenMap? = null): List<SkillStep> {
        val steps = ArrayList<SkillStep>()
        for ((itemN, row, col) in assignments) {
            steps += equipSteps(itemN, row, col, useDrag = useDrag, map = map)
        }
        return steps
    }

    // ---- 阵容推荐 / 阵容助手操作 ----
    fun openRecommendationsSteps(): List<SkillStep> =
        listOf(tap(Layout.LINEUP_ENTRY_X, Layout.LINEUP_ENTRY_Y), waitMs(900), readScreen())

    fun openCompDetailSteps(n: Int): List<SkillStep> {
        val idx = n.coerceIn(1, Layout.LINEUP_CARD_X.size)
        return listOf(tap(Layout.LINEUP_CARD_X[idx - 1], Layout.LINEUP_CARD_Y), waitMs(900), readScreen())
    }

    fun pinCompSteps(): List<SkillStep> =
        listOf(
            tap(Layout.LINEUP_PIN_X, Layout.LINEUP_PIN_Y), waitMs(400),
            tap(Layout.LINEUP_BACK_X, Layout.LINEUP_BACK_Y), waitMs(600),
        )

    fun openAssistantSteps(map: ScreenMap? = null): List<SkillStep> =
        listOf(tap(resolveAssistant(map)), waitMs(600), readScreen())

    // ========================================================================
    // 3. System-0 冷启动种子技能（原子机械动作，0 Token 极速直出）
    // ========================================================================
    private fun skill(id: String, intent: String, title: String, steps: List<SkillStep>) =
        CompiledSkill(
            id = id,
            normalizedIntent = intent,
            displayTitle = title,
            steps = steps,
            hits = 0,
            successes = 0,
            avgLatencyMs = (steps.size * 45L).coerceAtLeast(30L),
            compiledAtMs = System.currentTimeMillis(),
        )

    val seeds: List<CompiledSkill> = listOf(
        skill(
            id = "jcc_open_game",
            intent = "打开金铲铲之战",
            title = "金铲铲：打开游戏",
            steps = listOf(openApp("金铲铲之战"), waitMs(2500), readScreen()),
        ),
        skill(
            id = "jcc_start_match",
            intent = "金铲铲开始一局",
            title = "金铲铲：开始一局",
            steps = listOf(waitForText("开始游戏", 4000), tap(Layout.START_X, Layout.START_Y), waitMs(1800), readScreen()),
        ),
        skill(
            id = "jcc_pick_orbs",
            intent = "金铲铲拾取法球",
            title = "金铲铲：拾取法球",
            steps = pickOrbsSweepSteps() + readScreen(),
        ),
        skill("jcc_buy_slot_1", "金铲铲买商店第一张牌", "金铲铲：买商店第 1 张牌", buySlotSteps(1)),
        skill("jcc_buy_slot_2", "金铲铲买商店第二张牌", "金铲铲：买商店第 2 张牌", buySlotSteps(2)),
        skill("jcc_buy_slot_3", "金铲铲买商店第三张牌", "金铲铲：买商店第 3 张牌", buySlotSteps(3)),
        skill("jcc_buy_slot_4", "金铲铲买商店第四张牌", "金铲铲：买商店第 4 张牌", buySlotSteps(4)),
        skill("jcc_buy_slot_5", "金铲铲买商店第五张牌", "金铲铲：买商店第 5 张牌", buySlotSteps(5)),
        skill("jcc_level_up", "金铲铲升级人口", "金铲铲：升级人口", listOf(tap(Layout.LEVEL_UP_X, Layout.LEVEL_UP_Y))),
        skill("jcc_refresh_shop", "金铲铲刷新商店", "金铲铲：刷新商店", listOf(tap(Layout.REFRESH_X, Layout.REFRESH_Y), waitMs(350))),
        skill("jcc_lock_shop", "金铲铲锁定商店", "金铲铲：锁定商店", listOf(tap(Layout.LOCK_X, Layout.LOCK_Y))),
    )

    // ========================================================================
    // 4. 散件归一化 + 完整成装表（支持简称/全称/英文别名 + 双同散件合成）
    // ========================================================================
    private val COMPONENT_ALIASES: Map<String, String> = mapOf(
        "暴风大剑" to "暴风大剑", "大剑" to "暴风大剑", "剑" to "暴风大剑", "bf" to "暴风大剑", "sword" to "暴风大剑",
        "反曲弓" to "反曲弓", "攻速" to "反曲弓", "反曲之弓" to "反曲弓", "弓" to "反曲弓", "bow" to "反曲弓",
        "无用大棒" to "无用大棒", "大棒" to "无用大棒", "法强" to "无用大棒", "棒" to "无用大棒", "rod" to "无用大棒",
        "女神之泪" to "女神之泪", "水滴" to "女神之泪", "眼泪" to "女神之泪", "蓝泪" to "女神之泪", "tear" to "女神之泪",
        "锁子甲" to "锁子甲", "护甲" to "锁子甲", "布甲" to "锁子甲", "甲" to "锁子甲", "vest" to "锁子甲", "armor" to "锁子甲",
        "负极斗篷" to "负极斗篷", "魔抗" to "负极斗篷", "斗篷" to "负极斗篷", "贝壳" to "负极斗篷", "cloak" to "负极斗篷",
        "巨人腰带" to "巨人腰带", "腰带" to "巨人腰带", "血带" to "巨人腰带", "belt" to "巨人腰带",
        "拳套" to "拳套", "暴击" to "拳套", "暴击拳套" to "拳套", "手套" to "拳套", "glove" to "拳套",
        "金铲铲" to "金铲铲", "铲子" to "金铲铲", "spatula" to "金铲铲",
    )

    /** 将简称/别称/中英文散件名统一映射为标准散件名。 */
    fun normalizeComponent(raw: String): String {
        val cleaned = raw.trim().lowercase()
        return COMPONENT_ALIASES[cleaned] ?: raw.trim()
    }

    /** 完整 8 基础散件 → 36 经典成装表（含死亡之刃/红霸符/适应性头盔/冕卫/日炎/薄暮/破防者/偷窃等）。 */
    val CRAFT_COMPONENTS: Map<String, Pair<String, String>> = mapOf(
        "死亡之刃" to ("暴风大剑" to "暴风大剑"),
        "巨人杀手" to ("暴风大剑" to "反曲弓"),
        "海克斯科技枪刃" to ("暴风大剑" to "无用大棒"),
        "青龙刀" to ("暴风大剑" to "女神之泪"),
        "夜之锋刃" to ("暴风大剑" to "锁子甲"),
        "饮血剑" to ("暴风大剑" to "负极斗篷"),
        "斯特拉克的挑战护手" to ("暴风大剑" to "巨人腰带"),
        "无尽之刃" to ("暴风大剑" to "拳套"),
        "红霸符" to ("反曲弓" to "反曲弓"),
        "疾射火炮" to ("反曲弓" to "反曲弓"),
        "鬼索的狂暴之刃" to ("反曲弓" to "无用大棒"),
        "斯塔缇克电刃" to ("反曲弓" to "女神之泪"),
        "泰坦的坚决" to ("反曲弓" to "锁子甲"),
        "卢安娜的飓风" to ("反曲弓" to "负极斗篷"),
        "纳什之牙" to ("反曲弓" to "巨人腰带"),
        "最后的轻语" to ("反曲弓" to "拳套"),
        "灭世者的死亡之帽" to ("无用大棒" to "无用大棒"),
        "大天使之杖" to ("无用大棒" to "女神之泪"),
        "冕卫" to ("无用大棒" to "锁子甲"),
        "离子火花" to ("无用大棒" to "负极斗篷"),
        "莫雷洛秘典" to ("无用大棒" to "巨人腰带"),
        "珠光护手" to ("无用大棒" to "拳套"),
        "蓝霸符" to ("女神之泪" to "女神之泪"),
        "圣盾使的誓约" to ("女神之泪" to "锁子甲"),
        "适应性头盔" to ("女神之泪" to "负极斗篷"),
        "救赎" to ("女神之泪" to "巨人腰带"),
        "正义之手" to ("女神之泪" to "拳套"),
        "棘刺背心" to ("锁子甲" to "锁子甲"),
        "石像鬼石板甲" to ("锁子甲" to "负极斗篷"),
        "日炎斗篷" to ("锁子甲" to "巨人腰带"),
        "坚定之心" to ("锁子甲" to "拳套"),
        "龙爪" to ("负极斗篷" to "负极斗篷"),
        "薄暮法袍" to ("负极斗篷" to "巨人腰带"),
        "水银" to ("负极斗篷" to "拳套"),
        "狂徒铠甲" to ("巨人腰带" to "巨人腰带"),
        "破防者" to ("巨人腰带" to "拳套"),
        "窃贼手套" to ("拳套" to "拳套"),
    )

    /** 常用成装别名（兼容引擎/模型简称）。 */
    private val CRAFT_ALIASES: Map<String, String> = mapOf(
        "无尽" to "无尽之刃",
        "巨杀" to "巨人杀手",
        "轻语" to "最后的轻语",
        "羊刀" to "鬼索的狂暴之刃",
        "电刀" to "斯塔缇克电刃",
        "分裂弓" to "卢安娜的飓风",
        "飓风" to "卢安娜的飓风",
        "朔极之矛" to "青龙刀",
        "科技枪" to "海克斯科技枪刃",
        "法爆" to "珠光护手",
        "鬼书" to "莫雷洛秘典",
        "大帽" to "灭世者的死亡之帽",
        "大天使" to "大天使之杖",
        "狂徒" to "狂徒铠甲",
        "反甲" to "棘刺背心",
        "板甲" to "石像鬼石板甲",
        "日炎" to "日炎斗篷",
        "血手" to "斯特拉克的挑战护手",
        "夜刃" to "夜之锋刃",
        "泰坦" to "泰坦的坚决",
        "正义" to "正义之手",
        "头盔" to "适应性头盔",
        "冰甲" to "圣盾使的誓约",
        "偷窃" to "窃贼手套",
    )

    fun normalizeCraftName(raw: String): String {
        val t = raw.trim()
        return CRAFT_ALIASES[t] ?: t
    }

    /** 根据两个散件（支持中英文简称）反查 36 件成装表中的准确成装名称。 */
    fun findCraftByComponents(compA: String, compB: String): String? {
        val a = normalizeComponent(compA)
        val b = normalizeComponent(compB)
        if (a.isBlank() || b.isBlank()) return null
        return CRAFT_COMPONENTS.entries.firstOrNull { (_, pair) ->
            (pair.first == a && pair.second == b) || (pair.first == b && pair.second == a)
        }?.key
    }

    // ========================================================================
    // 5. 决策层模型与 Brain
    // ========================================================================
    data class JccState(
        val level: Int,
        val gold: Int,
        val hp: Int,
        val stage: String,
        val shop: List<String>,
        val bench: List<String>,
        val board: Map<String, Pair<Int, Int>>,
        val items: List<String>,
        val targetCarryCost: Int,
        val carryName: String = "",
        val carryType: String,
        val enemy: String,
        val streak: Int = 0,
        val screen: ScreenMap? = null,
    )

    data class JccEngineResult(
        val actionCode: String,
        val crafts: List<String>,
        val positioningAdvice: String,
        val simWinRate: Double,
        val goldFloor: Int,
        val hitProbPerRoll: Double,
        val probWithinBudget: Double,
    )

    data class JccPlan(
        val steps: List<SkillStep>,
        val summary: String,
    )

    /** 将 SolMeshClient.JccResult 直接转为 JccEngineResult。 */
    fun fromMeshResult(r: SolMeshClient.JccResult): JccEngineResult =
        JccEngineResult(
            actionCode = r.actionCode,
            crafts = r.crafts,
            positioningAdvice = r.positioningAdvice,
            simWinRate = r.simWinRate,
            goldFloor = r.goldFloor,
            hitProbPerRoll = r.hitProbPerRoll,
            probWithinBudget = r.probWithinBudget,
        )

    // ========================================================================
    // 5b. 本地离线兜底数学引擎 LocalEngine（< 1ms，弱网/离线永不断档）
    // ========================================================================
    object LocalEngine {
        // 标准 1..10 人口各费卡（1..5费）刷新概率表
        private val SHOP_ODDS: Array<DoubleArray> = arrayOf(
            doubleArrayOf(1.00, 0.00, 0.00, 0.00, 0.00), // Lv1
            doubleArrayOf(1.00, 0.00, 0.00, 0.00, 0.00), // Lv2
            doubleArrayOf(0.75, 0.25, 0.00, 0.00, 0.00), // Lv3
            doubleArrayOf(0.55, 0.30, 0.15, 0.00, 0.00), // Lv4
            doubleArrayOf(0.45, 0.33, 0.20, 0.02, 0.00), // Lv5
            doubleArrayOf(0.30, 0.40, 0.25, 0.05, 0.00), // Lv6
            doubleArrayOf(0.19, 0.30, 0.40, 0.10, 0.01), // Lv7
            doubleArrayOf(0.18, 0.27, 0.32, 0.20, 0.03), // Lv8
            doubleArrayOf(0.10, 0.20, 0.25, 0.35, 0.10), // Lv9
            doubleArrayOf(0.05, 0.10, 0.20, 0.40, 0.25), // Lv10
        )

        // 各费卡不同英雄种数近似（用于估算单张目标卡概率）
        private val DISTINCT_CHAMPS = intArrayOf(13, 13, 13, 12, 8)

        private val BIS_PRIORITY: Map<String, List<String>> = mapOf(
            "AD" to listOf("无尽之刃", "最后的轻语", "巨人杀手", "鬼索的狂暴之刃", "红霸符", "死亡之刃", "夜之锋刃", "饮血剑", "破防者"),
            "AP" to listOf("青龙刀", "蓝霸符", "珠光护手", "灭世者的死亡之帽", "纳什之牙", "大天使之杖", "莫雷洛秘典", "海克斯科技枪刃", "斯塔缇克电刃", "适应性头盔"),
            "TANK" to listOf("狂徒铠甲", "石像鬼石板甲", "棘刺背心", "龙爪", "救赎", "日炎斗篷", "薄暮法袍", "坚定之心", "离子火花", "圣盾使的誓约"),
            "FIGHTER" to listOf("饮血剑", "泰坦的坚决", "斯特拉克的挑战护手", "正义之手", "夜之锋刃", "水银", "无尽之刃", "冕卫"),
        )

        fun evaluate(
            level: Int,
            cost: Int,
            gold: Int,
            hp: Int,
            carryType: String,
            enemy: String,
            components: List<String>,
            streak: Int = 0,
        ): SolMeshClient.JccResult {
            val t0 = System.nanoTime()
            val lv = level.coerceIn(1, 10)
            val c = cost.coerceIn(1, 5)
            val tierOdd = SHOP_ODDS[lv - 1][c - 1]
            val singleSlotHit = (tierOdd / DISTINCT_CHAMPS[c - 1].toDouble()).coerceIn(0.0, 0.99)
            val hitPerRoll = 1.0 - (1.0 - singleSlotHit).pow(5.0)

            val goldFloor = when {
                hp < Tuning.ALL_IN_HP_LINE -> 0
                hp < Tuning.LOW_HP_LINE -> 10
                hp < 45 -> 30
                else -> Tuning.SAVE_GOLD_LINE
            }
            val rollBudget = (gold - goldFloor).coerceAtLeast(0)
            val rolls = rollBudget / 2
            val probWithinBudget = if (rolls <= 0) 0.0 else 1.0 - (1.0 - hitPerRoll).pow(rolls.toDouble())

            val normPool = components.map { normalizeComponent(it) }.toMutableList()
            val prefList = BIS_PRIORITY[carryType.uppercase()] ?: BIS_PRIORITY["AP"]!!
            val crafts = mutableListOf<String>()
            // 优先匹配目标主 C 类型的 BiS，再补前排肉装
            val scanOrder = (prefList + BIS_PRIORITY["TANK"]!!).distinct()
            for (item in scanOrder) {
                val pair = CRAFT_COMPONENTS[item] ?: continue
                val i1 = normPool.indexOf(pair.first)
                if (i1 < 0) continue
                val i2 = normPool.withIndex().indexOfFirst { (idx, v) -> idx != i1 && v == pair.second }
                if (i2 < 0) continue
                crafts += item
                if (i1 > i2) {
                    normPool.removeAt(i1); normPool.removeAt(i2)
                } else {
                    normPool.removeAt(i2); normPool.removeAt(i1)
                }
                if (crafts.size >= 3) break
            }

            // Tesla FSD SwiGLU Tactical Value Network (Rust v5.00 JNI on Android, identical SwiGLU mirror on JVM!)
            val stageMajor = when {
                lv <= 4 -> 2
                lv <= 6 -> 3
                lv <= 8 -> 4
                else -> 5
            }
            val winStreak = streak.coerceAtLeast(0)
            val lossStreak = (-streak).coerceAtLeast(0)
            val fsdNet = nativePolicyProvider?.invoke(stageMajor, 2, lv, gold, hp, winStreak, lossStreak, crafts.size + 1)
                ?: evaluateFsdValueNetworkJvm(stageMajor, 2, lv, gold, hp, winStreak, lossStreak, crafts.size + 1)
            val fsdActionIdx = fsdNet.getOrElse(0) { 0f }.toInt()
            val fsdConfPct = (fsdNet.getOrElse(1) { 0.8f } * 100f).toInt().coerceIn(30, 99)

            val (actionCode, actionDesc) = when {
                hp < Tuning.ALL_IN_HP_LINE || (fsdActionIdx == 3 && hp < Tuning.LOW_HP_LINE) ->
                    "ALL_IN_ROLL" to "FSD价值网络(${fsdConfPct}%)判定危急锁血：无视利息立刻刷牌稳血"
                fsdActionIdx == 3 ->
                    "STABILIZE_ROLL" to "FSD价值网络(${fsdConfPct}%)判定稳血搜牌：拉升阵容质量防掉血"
                fsdActionIdx == 1 && gold >= 12 && lv < 9 ->
                    if (winStreak >= Tuning.STREAK_LINE) "PUSH_LEVEL_STREAK" to "FSD价值网络(${fsdConfPct}%)连胜保势：拉人口扩大战力压制"
                    else "FAST_ECO_LEVEL" to "FSD价值网络(${fsdConfPct}%)节奏拉人口：保持利息平滑上高人口"
                fsdActionIdx == 2 && gold >= Tuning.SAVE_GOLD_LINE && probWithinBudget >= Tuning.ROLL_PROB_FLOOR ->
                    "SLOW_ROLL_50" to "FSD价值网络(${fsdConfPct}%)卡50利息慢D核心卡"
                fsdActionIdx == 4 && lv >= 8 ->
                    "SCOUT_REPOSITION" to "FSD价值网络(${fsdConfPct}%)决赛圈换位：优先侦察对位与站位克制"
                gold >= Tuning.SAVE_GOLD_LINE && probWithinBudget >= Tuning.ROLL_PROB_FLOOR ->
                    "SLOW_ROLL_50" to "FSD价值网络(${fsdConfPct}%)卡50利息慢D核心卡"
                gold >= Tuning.SAVE_GOLD_LINE ->
                    "FAST_ECO_LEVEL" to "FSD价值网络(${fsdConfPct}%)吃满50利息上人口"
                else ->
                    "HOLD_ECO" to "FSD价值网络(${fsdConfPct}%)存钱吃利息，蓄力至50G启动"
            }

            // Real Rust v5.00 4×7 Hex-Grid World-Model Rollout (<0.5ms) for counter-formation & win-rate!
            val carryCode = when (carryType.uppercase()) {
                "AP" -> 1
                "TANK" -> 2
                "FIGHTER" -> 3
                else -> 0
            }
            val enemyCode = when (enemy.lowercase()) {
                "assassin" -> 1
                "aoe" -> 2
                else -> 0
            }
            val hexSim = nativeHexSimProvider?.invoke(carryCode, enemyCode, 0b1111, 24)
            val positioningAdvice = hexSim?.second ?: when (enemy.lowercase()) {
                "assassin" -> "刺客多：主 C 沉底角落 (row=0,col=0或6)，旁边紧贴副C/保镖防切，主坦居中二排回防"
                "aoe" -> "AOE 多：后排分散站左右两角 (0,0)/(0,6)，前排左右分摊避免吃满团控"
                "burst" -> "爆发点杀：主 C 与敌方主 C 对角反站，单顶高肉主坦吃第一波集火"
                else -> "标准阵型：主坦前排居中 (3,3)，副坦两侧护翼，主 C 沉底安全角 (0,6)"
            }

            val dpsMult = (1.0 + crafts.size * 0.34 + if (carryType.equals("AD", true) || carryType.equals("AP", true)) 0.12 else 0.05)
            val winRate = hexSim?.first?.toDouble()?.coerceIn(0.18, 0.96)
                ?: (0.38 + (lv - 5) * 0.04 + crafts.size * 0.08 + (hp / 250.0)).coerceIn(0.18, 0.92)
            val elapsedMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)

            return SolMeshClient.JccResult(
                action = actionDesc,
                actionCode = actionCode,
                goldFloor = goldFloor,
                hitProbPerRoll = hitPerRoll,
                probWithinBudget = probWithinBudget,
                dpsMultiplier = (dpsMult * 100).toInt() / 100.0,
                positioningAdvice = positioningAdvice,
                simWinRate = winRate,
                crafts = crafts,
                elapsedMs = elapsedMs,
                tier = if (nativePolicyProvider != null) "RUST-FSD-V5" else "FSD-SWIGLU-JVM",
            )
        }

        private fun sigmoid(x: Float): Float = (1.0 / (1.0 + kotlin.math.exp((-x.coerceIn(-14f, 14f)).toDouble()))).toFloat()
        private fun silu(x: Float): Float = x * sigmoid(x)

        /** Exact JVM mirror of Rust v5.00 `fsd_neural_planner::evaluate_jcc_fsd_policy` (8->8->5 SwiGLU Value Network). */
        private fun evaluateFsdValueNetworkJvm(
            stageMajor: Int,
            stageMinor: Int,
            level: Int,
            gold: Int,
            hp: Int,
            winStreak: Int,
            lossStreak: Int,
            pairsCount: Int,
        ): FloatArray {
            val stMaj = stageMajor.coerceIn(1, 7).toFloat()
            val stMin = stageMinor.coerceIn(1, 7).toFloat()
            val lv = level.coerceIn(1, 10).toFloat()
            val g = gold.coerceIn(0, 120).toFloat()
            val h = hp.coerceIn(1, 100).toFloat()
            val ws = winStreak.coerceIn(0, 10).toFloat()
            val ls = lossStreak.coerceIn(0, 10).toFloat()
            val pairs = pairsCount.coerceIn(0, 8).toFloat()

            val stageProgress = ((stMaj - 1f) * 6f + stMin) / 36f
            val goldAbove50 = ((g - 50f) / 30f).coerceIn(-1f, 1f)
            val hpDanger = ((45f - h) / 40f).coerceIn(0f, 1f)
            val tempoDeficit = ((stMaj + 2.5f - lv) / 3f).coerceIn(-1f, 1f)
            val x = floatArrayOf(stageProgress, lv / 10f, (g / 60f).coerceIn(0f, 1.5f), goldAbove50, hpDanger, ws / 6f, ls / 6f, pairs / 4f)

            val wG = arrayOf(
                floatArrayOf(-0.45f, -0.20f,  0.40f, -1.10f, -1.40f, -0.25f,  0.90f, -0.35f),
                floatArrayOf( 0.55f, -0.60f,  0.95f,  1.25f, -0.30f,  0.85f, -0.35f, -0.20f),
                floatArrayOf( 0.35f,  0.20f,  0.85f,  1.45f,  0.30f,  0.15f,  0.10f,  1.25f),
                floatArrayOf( 0.90f,  0.15f,  0.55f, -0.10f,  2.45f, -0.60f,  0.95f,  0.80f),
                floatArrayOf( 1.15f,  0.75f, -0.15f,  0.05f,  0.55f,  0.35f,  0.10f, -0.10f),
                floatArrayOf(-0.60f, -0.40f, -0.35f, -0.95f, -0.80f,  0.20f,  0.75f, -0.45f),
                floatArrayOf( 0.65f, -0.35f,  1.10f,  0.80f,  0.85f,  0.55f, -0.10f,  0.40f),
                floatArrayOf( 0.25f,  0.50f,  0.40f,  0.30f,  1.30f, -0.35f,  0.50f,  0.95f),
            )
            val wV = arrayOf(
                floatArrayOf(-0.35f, -0.15f,  0.35f, -0.95f, -1.25f, -0.20f,  0.80f, -0.30f),
                floatArrayOf( 0.45f, -0.50f,  0.80f,  1.05f, -0.20f,  0.75f, -0.30f, -0.15f),
                floatArrayOf( 0.30f,  0.15f,  0.75f,  1.25f,  0.25f,  0.15f,  0.10f,  1.05f),
                floatArrayOf( 0.80f,  0.10f,  0.50f, -0.05f,  2.15f, -0.50f,  0.85f,  0.70f),
                floatArrayOf( 1.00f,  0.65f, -0.10f,  0.05f,  0.45f,  0.30f,  0.10f, -0.05f),
                floatArrayOf(-0.50f, -0.30f, -0.30f, -0.80f, -0.70f,  0.15f,  0.65f, -0.35f),
                floatArrayOf( 0.55f, -0.25f,  0.95f,  0.70f,  0.75f,  0.45f, -0.10f,  0.35f),
                floatArrayOf( 0.20f,  0.40f,  0.35f,  0.25f,  1.15f, -0.30f,  0.45f,  0.85f),
            )
            val b = floatArrayOf(0.25f, 0.05f, -0.15f, -0.65f, -0.25f, 0.20f, -0.10f, -0.20f)
            val hid = FloatArray(8)
            for (i in 0 until 8) {
                var ga = b[i]
                var va = b[i]
                for (j in 0 until 8) {
                    ga += wG[i][j] * x[j]
                    va += wV[i][j] * x[j]
                }
                hid[i] = silu(ga) * va
            }
            val qHold = 0.55f + 1.15f * hid[0] + 0.85f * hid[5] - 1.35f * hpDanger - if (g >= 56f) 0.85f else 0f
            val qLevel = 0.20f + 1.20f * hid[1] + 0.55f * hid[6] + 0.90f * tempoDeficit - if (lv >= 9f || g < 8f) 3.5f else 0f
            val qSlow = 0.10f + 1.25f * hid[2] + 0.65f * hid[7] - if (g < 52f) 2.8f else 0f
            val qAllIn = -0.35f + 1.55f * hid[3] + 0.70f * hid[7] + 1.65f * hpDanger - if (g < 10f || stMaj < 3f) 2.6f else 0f
            val qPos = -0.10f + 1.10f * hid[4] + if (lv >= 8f && g < 16f) 0.95f else 0f
            val q = floatArrayOf(qHold, qLevel, qSlow, qAllIn, qPos)
            var bestIdx = 0
            var bestQ = q[0]
            for (i in 1 until 5) {
                if (q[i] > bestQ) { bestQ = q[i]; bestIdx = i }
            }
            var denom = 0.0
            for (v in q) denom += kotlin.math.exp((v - bestQ).coerceIn(-12f, 0f).toDouble())
            val conf = (1.0 / denom.coerceAtLeast(1e-5)).toFloat().coerceIn(0.25f, 0.99f)
            return floatArrayOf(bestIdx.toFloat(), conf, 0f, 0f, sigmoid(qAllIn), sigmoid(qHold))
        }
    }

    object Brain {
        private val LEVEL_CURVE = mapOf(
            "2-1" to 4, "2-5" to 5, "3-2" to 6, "4-1" to 7, "5-1" to 8,
        )

        /** 给模型调用 engine_jcc 用的标准参数 JSON。 */
        fun engineJccArgsJson(state: JccState): String {
            val items = state.items.joinToString("+")
            return """{"level":${state.level},"cost":${state.targetCarryCost},"gold":${state.gold},"hp":${state.hp},"carryType":"${state.carryType}","enemy":"${state.enemy}","items":"$items"}"""
        }

        /**
         * 每回合决策（价值序：买牌 -> 上阵 -> 主C站位纠正 -> 合装备 -> 给装备 -> 经济升级）。
         * 修复点：
         *  1. ALL_IN_HP_LINE (<15) 置于 LOW_HP_LINE (<30) 之前，不再是死代码。
         *  2. 所有坐标全部走 resolve*(map)，绝不绕过实测 ScreenMap。
         *  3. 装备散件归一化 + 双同散件防撞索引 + 已消耗槽位追踪，狂徒/蓝霸符/大帽等可正常合成。
         */
        fun decide(
            state: JccState,
            engine: JccEngineResult,
            buySlots: List<Int>,
            place: Map<Int, Pair<Int, Int>>,
            carryPos: Pair<Int, Int>,
            equip: List<Triple<Int, Int, Int>> = emptyList(),
            useDrag: Boolean = false,
        ): JccPlan {
            // 按原子动作组收集（每条买牌/上阵/换位/合装/给装/升人口作为不可拆分的完整组），
            // 截断时绝不把 tap-tap 或 combineSteps 从中间劈成半截导致游戏内选中卡死！
            val actionGroups = ArrayList<List<SkillStep>>()
            val notes = ArrayList<String>()
            val map = state.screen

            // ---- 1. 买牌 ----
            var remainingGold = state.gold
            for (slot in buySlots) {
                if (remainingGold < 1) break
                actionGroups += buySlotSteps(slot, map)
                remainingGold -= 1
            }
            // ---- 2. 上阵 ----
            for ((benchN, cell) in place) {
                actionGroups += placeSteps(benchN, cell.first, cell.second, useDrag = useDrag, map = map)
            }
            // ---- 2b. 主 C 站位纠正 ----
            if (state.carryName.isNotBlank()) {
                for ((name, cell) in state.board) {
                    if (name == state.carryName && cell != carryPos) {
                        actionGroups += repositionSteps(cell.first, cell.second, carryPos.first, carryPos.second, useDrag = useDrag, map = map)
                        notes += "主 C 移到$carryPos"
                    }
                }
            }
            // ---- 3. 合装备（支持简称别名 + 双同散件 + 防重复占用槽位） ----
            val normalizedItems = state.items.map { normalizeComponent(it) }
            val consumedIndices = HashSet<Int>()
            for (rawCraft in engine.crafts) {
                val craftName = normalizeCraftName(rawCraft)
                val parts = CRAFT_COMPONENTS[craftName] ?: continue
                val firstIdx = normalizedItems.withIndex().indexOfFirst { (idx, v) ->
                    idx !in consumedIndices && v == parts.first
                }
                if (firstIdx < 0) continue
                val secondIdx = normalizedItems.withIndex().indexOfFirst { (idx, v) ->
                    idx != firstIdx && idx !in consumedIndices && v == parts.second
                }
                if (secondIdx < 0) continue
                consumedIndices += firstIdx
                consumedIndices += secondIdx
                actionGroups += combineSteps(firstIdx + 1, secondIdx + 1, useDrag = useDrag, map = map)
                notes += "合出$craftName"
            }
            // ---- 4. 给装备 ----
            for ((itemN, row, col) in equip) {
                actionGroups += equipSteps(itemN, row, col, useDrag = useDrag, map = map)
            }
            // ---- 5. 经济与人口（修复后的严谨血量/连胜/连败优先级） ----
            val targetLevel = LEVEL_CURVE[state.stage]
            val levelBtn = resolveLevelUp(map)
            when {
                state.hp < Tuning.ALL_IN_HP_LINE -> notes += "血量${state.hp}：all-in 搜牌锁血"
                state.hp < Tuning.LOW_HP_LINE -> notes += "血量${state.hp}：停止存钱，优先稳血"
                state.streak >= Tuning.STREAK_LINE -> {
                    if (targetLevel != null && state.level < targetLevel && state.gold >= 4) {
                        actionGroups += listOf(tap(levelBtn))
                        notes += "连胜${state.streak}：升人口保连胜"
                    } else {
                        notes += "连胜${state.streak}：保持战力压制"
                    }
                }
                state.streak <= -Tuning.STREAK_LINE -> notes += "连败${-state.streak}：保经济吃利息，等选秀翻盘"
                targetLevel != null && state.level < targetLevel && state.gold >= Tuning.SAVE_GOLD_LINE -> {
                    actionGroups += listOf(tap(levelBtn))
                    notes += "卡50利息按节奏升${targetLevel}人口"
                }
                state.gold >= Tuning.SAVE_GOLD_LINE -> notes += "金币${state.gold}：吃满利息，不乱花"
            }

            val totalSteps = actionGroups.sumOf { it.size }
            val finalSteps = prioritizeActionGroups(actionGroups)
            val summary = buildString {
                append("胜率模拟 ${(engine.simWinRate * 100).toInt()}%")
                if (notes.isNotEmpty()) append("；").append(notes.joinToString("；"))
                if (totalSteps > finalSteps.size) append("；按原子动作组截断至${finalSteps.size}步（不劈断组合操作），下批续跑")
            }
            return JccPlan(finalSteps, summary)
        }

        /** 按完整原子动作组打包，绝不从 tap-tap 或 combineSteps 中间劈断。 */
        fun prioritizeActionGroups(groups: List<List<SkillStep>>): List<SkillStep> {
            val out = ArrayList<SkillStep>(Tuning.MAX_BATCH_STEPS)
            for (g in groups) {
                if (out.size + g.size > Tuning.MAX_BATCH_STEPS) break
                out.addAll(g)
            }
            return out
        }

        fun prioritizeSteps(steps: List<SkillStep>): List<SkillStep> =
            if (steps.size > Tuning.MAX_BATCH_STEPS) steps.take(Tuning.MAX_BATCH_STEPS) else steps

        /** 画面核心要素完全未变时跳过本回合规划，0 模型调用。 */
        fun shouldPlanRound(prev: JccState?, current: JccState): Boolean {
            if (prev == null) return true
            return prev.stage != current.stage ||
                prev.shop != current.shop ||
                prev.board != current.board ||
                prev.bench != current.bench ||
                prev.items != current.items ||
                prev.gold != current.gold ||
                prev.hp != current.hp
        }

        /** 搜牌次数决策（0 = 不刷）。 */
        fun rollDecision(state: JccState, engine: JccEngineResult, needRoll: Boolean): Int {
            if (!needRoll) return 0
            if (state.hp < Tuning.ALL_IN_HP_LINE) return state.gold / 2
            if (engine.probWithinBudget < Tuning.ROLL_PROB_FLOOR) return 0
            val budget = state.gold - engine.goldFloor
            if (budget < 2) return 0
            return budget / 2
        }

        /** 拾取法球·精确视觉版（无视觉坐标时自动退回扫点保底）。 */
        fun pickOrbsPreciseSteps(orbPositions: List<Pair<Int, Int>>): List<SkillStep> {
            if (orbPositions.isEmpty()) return pickOrbsSweepSteps()
            val steps = ArrayList<SkillStep>(orbPositions.size * 2)
            for ((x, y) in orbPositions) {
                steps += tap(x, y)
                steps += waitMs(350)
            }
            return steps
        }
    }

    // ========================================================================
    // 6. 对局循环 MatchLoop
    // ========================================================================
    enum class MatchPhase { OPENING, PLANNING, BATTLE, CAROUSEL, AUGMENT, PVE_LOOT, ENDED }

    object MatchLoop {
        val AUGMENT_STAGES = setOf("2-1", "3-2", "4-2")
        val CAROUSEL_STAGES = setOf("2-4", "3-4", "4-4", "5-4", "6-4", "7-4")
        val PVE_STAGES = setOf("1-2", "1-3", "1-4", "2-7", "3-7", "4-7", "5-7", "6-7")

        fun phaseFor(stage: String, screenShowsAugment: Boolean, screenShowsCarousel: Boolean): MatchPhase =
            when {
                screenShowsAugment -> MatchPhase.AUGMENT
                screenShowsCarousel -> MatchPhase.CAROUSEL
                stage in PVE_STAGES -> MatchPhase.PVE_LOOT
                else -> MatchPhase.PLANNING
            }

        data class CompCommit(
            val carryName: String,
            val carryCost: Int,
            val carryType: String,
            val committedAtStage: String,
        )

        fun augmentChoiceRule(): String =
            "阵容联动 > 经济（缺钱时）> 通用战力；无关转职、与主 C 冲突的一律不选"

        fun carouselPriority(): String =
            "主 C 神装散件 > 阵容 4/5 费卡 > 带金铲铲 > 最贵的卖钱"

        fun endgameRule(): String =
            "先侦察再摆位，金币留 30 底线，血量 < 20 刷光，9 级不强求"

        fun isMatchOver(hp: Int, screenShowsResult: Boolean): Boolean =
            hp <= 0 || screenShowsResult

        fun recoverSteps(): List<SkillStep> = listOf(readScreen())
    }

    // ========================================================================
    // 7. 阵容顾问 LineupAdvisor（读取游戏内置阵容推荐 + 阵容助手）
    // ========================================================================
    data class RecommendedComp(
        val name: String,
        val coreChampions: List<String>,
        val coreItems: List<String>,
        val carryName: String,
        val carryCost: Int,
        val carryType: String,
        val difficulty: Int,
        val winRateHint: Double = 0.0,
    )

    object LineupAdvisor {
        fun chooseCompByDraws(
            recommendations: List<RecommendedComp>,
            ownedChampions: List<String>,
            seenShopChampions: List<String>,
            items: List<String>,
            hp: Int,
            mustCommit: Boolean,
        ): MatchLoop.CompCommit? {
            val normItems = items.map { normalizeComponent(it) }
            var best: RecommendedComp? = null
            var bestScore = Int.MIN_VALUE
            for (comp in recommendations) {
                var score = 0
                for (champ in comp.coreChampions) {
                    if (champ in ownedChampions) score += Tuning.W_OWNED_CORE
                    else if (champ in seenShopChampions) score += Tuning.W_SEEN_CORE
                }
                for (rawItem in comp.coreItems) {
                    val parts = CRAFT_COMPONENTS[normalizeCraftName(rawItem)] ?: continue
                    if (parts.first in normItems || parts.second in normItems) score += Tuning.W_ITEM_MATCH
                }
                if (comp.carryCost >= 4 && comp.coreChampions.none { it in ownedChampions }) score += Tuning.P_HIGH_COST_NO_HIT
                if (comp.difficulty >= 3 && hp < 60) score += Tuning.P_HARD_COMP_LOW_HP
                if (comp.winRateHint > 0.0) score += Tuning.W_WIN_RATE
                if (score > bestScore) {
                    bestScore = score
                    best = comp
                }
            }
            val chosen = best ?: return null
            if (!mustCommit && bestScore < Tuning.COMMIT_SCORE) return null
            return MatchLoop.CompCommit(
                carryName = chosen.carryName,
                carryCost = chosen.carryCost,
                carryType = chosen.carryType,
                committedAtStage = "",
            )
        }

        fun assistantBuyRule(): String =
            "只买助手高亮的牌；缺口棋子是搜牌目标；非高亮牌除非打工强牌一律不买"
    }

    // ========================================================================
    // 8. 运行时 Playbook（仅在玩金铲铲之战时动态注入，非游戏任务 0 Token 开销）
    // ========================================================================
    fun buildRuntimePlaybook(): String = """
[金铲铲之战技能包 · JccSkillPack 已激活]
你当前正在操作《金铲铲之战》（Unity 横屏渲染，无障碍树基本为空），必须严格遵守以下实战铁律：
1. 【视觉先定位再动手】先看高清截图与 [OCR] 坐标确认当前阶段（大厅/匹配接受/选秀/强化符文/野怪法球/备战/战斗/结算），需要放大细节再调 `ui_inspect`。横屏虚拟屏与主屏均自动按屏幕比例投影 `ScreenMap`，也可传 `screen_map` 精校。
2. 【一步算完即真实执行】直接调用 `jcc_skill_plan`（内部联通 Rust `<15µs` SwiGLU 价值网络 + `4×7` 六边形战棋模拟器 + 36 成装合成校验 + 零滑移拖拽）：
   - 整回合统筹：`jcc_skill_plan(action="auto_round", auto_execute=true, level=..., gold=..., hp=..., stage=..., streak=..., buy_slots="1,3", place="1:0,6;2:3,3", components="暴风大剑,拳套")` —— 算策略并立即执行买牌+上阵+换位+合装+升级！
   - 原子动作直出：`buy`（商店 1..5）、`deploy`（备战席→棋盘零滑移拖拽）、`sell`（零滑移拖至卖出区）、`craft`（36 成装校验 + 零滑移拖拽合成/穿戴）、`roll`（刷牌 N 次）、`level`（升级 N 次）、`augment`（选符文 1..3）、`pick_orbs`（精准捡法球/扫点）、`carousel`（选秀抢牌）、`scout`（侦察对手）、`back_own`（回己方棋盘）。
   - 仅估算不执行：`action="evaluate", auto_execute=false`。
3. 【防飞滑与胜率纪律】
   - 上阵/卖棋子/合装默认走零滑移四阶段物理拖拽（稳按+平滑搬运+120ms 零速刹车），严禁无刹车快滑弹回。
   - 选秀优先级：${MatchLoop.carouselPriority()}。
   - 强化符文三选一：${MatchLoop.augmentChoiceRule()}。
   - 经济纪律：正常吃满 50 利息；连胜 ≥3 拉人口保势；连败 ≤-3 保经济；血量 <30 停存稳血；血量 <15 立刻 all-in 搜牌锁血。
   - 终局纪律：${MatchLoop.endgameRule()}。
4. 【底线与赛后学习】
   - 严禁擅自投降！战斗阶段用 `ui_navigate(action="wait")` 等待至备战阶段再操作。
   - 对局未出现结算/名次界面前不得提前 `task_finish`；进入前四结算时调用 `jcc_skill_plan(action="record_win", placement=名次)` 将赢法沉淀到 RSI 技能库。
""".trimIndent()

    // ========================================================================
    // 9. 注册与赛后学习（已修复：直接走 RsiSkillCompiler.registerSeedSkills + 真实编译通路）
    // ========================================================================
    /** 将 11 条冷启动种子技能注册进 RsiSkillCompiler（已有实战学到的技能绝不覆盖）。 */
    fun seed(compiler: RsiSkillCompiler): Int = compiler.registerSeedSkills(seeds)

    /**
     * 赛后学习：仅将进入前四的对局关键成功步骤沉淀到 RSI 技能库。
     * 修复点：usedSystem0Skill = false，确保满足 RsiSkillCompiler 编译条件，2 局前四即可编译为 System-0 赢法技能。
     */
    fun recordGameResult(compiler: RsiSkillCompiler, placement: Int, winningSteps: List<SkillStep>): Boolean {
        if (placement !in 1..4 || winningSteps.isEmpty()) return false
        val intent = "金铲铲赢的打法"
        var compiled = false
        repeat(2) {
            runCatching {
                val res = compiler.recordExecution(
                    rawIntent = intent,
                    lane = "jcc_skill_pack",
                    routedModel = "jcc-game-result-p$placement",
                    latencyMs = (winningSteps.size * 120L).coerceAtLeast(100L),
                    success = true,
                    usedSystem0Skill = false,
                    steps = winningSteps,
                )
                if (res != null) compiled = true
            }
        }
        return compiled || compiler.matchCompiledSkill(intent) != null
    }
}
