/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project (v9.6.0 Muse Living AI Companion Store)
 */

package ai.sol.next.pet

import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Muse-grade Living AI Companion emotional & autonomous execution state machine.
 * Preserves legacy `WAITING` and `ERROR` entries for 100% compatibility with existing callers
 * (`SolCanvasRoot`, `SolDesktopBridgeManager`, `SolOrbitLiveVoiceScreen`).
 */
enum class StarPetMood(val labelZh: String, val bubbleZh: String) {
    IDLE("待命陪伴", "随时待命，轻点或语音唤我即可出发"),
    HAPPY("心情愉悦", "一切顺顺利利，继续保持好节奏 ✦"),
    LISTENING("专注倾听", "我在认真听你说完每一句…"),
    THINKING("深度思考", "正在梳理上下文与最佳执行方案…"),
    WORKING("自主执行", "正在后台安静推进任务，无需打扰你"),
    CELEBRATING("达成庆祝", "目标达成！结果已为你整理完毕 ✦"),
    SLEEPING("夜间静息", "夜深了，我进入低耗守护模式，有事轻唤即可"),
    FOCUSING("心流专注", "已开启安静专注守护，屏蔽非紧急打扰"),
    NEEDS_APPROVAL("待你确认", "有一项敏感外部操作等待你的授权确认"),
    WAITING("等待确认", "有一项关键操作正等你确认后继续"),
    ERROR("轻度异常", "刚刚遇到一点小波动，深呼吸后随时可以重试"),
    ;

    fun bubbleFor(petName: String): String {
        val clean = petName.trim().ifBlank { StarPetState.DEFAULT_NAME }
        return when (this) {
            IDLE -> "${clean}正在待命，轻点或喊我随时出发"
            HAPPY -> "状态很棒！${clean}陪你保持今天的好节奏 ✦"
            LISTENING -> "${clean}正在专注倾听你说的每一个字…"
            THINKING -> "${clean}正在推演步骤与依赖条件…"
            WORKING -> "${clean}正在后台安静推进任务中…"
            CELEBRATING -> "漂亮！${clean}已完成目标并归档结果 ✦"
            SLEEPING -> "夜深了，${clean}已切换低耗静息守护 zZ"
            FOCUSING -> "${clean}正在陪你沉浸心流专注"
            NEEDS_APPROVAL -> "安全提醒：${clean}需要你确认一项外部操作"
            WAITING -> "${clean}正等你点头确认下一步操作"
            ERROR -> "刚刚卡了一下，${clean}随时准备重新尝试"
        }
    }
}

/**
 * 4 Featured 3D Studio Living Companions for Sol Next Muse Pet:
 * 1. `SPIRIT_FOX` — 「灵狐 · 朔」 (Default 3D cream-velvet baby cloud-fox with glacier-blue cloud tail)
 * 2. `CLOUD_CAPYBARA` — 「云豚 · 悠」 (3D caramel plush Zen cloud-capybara with amber star crystal)
 * 3. `OBSIDIAN_CAT` — 「玄猫 · 墨」 (3D matte obsidian-velvet kitten with holographic cyan-amber visor)
 * 4. `LUMINA_JELLY` — 「浮光水母 · 汐」 (3D frosted iridescent crystal jellyfish)
 *
 * Legacy skin names (`ORIGAMI_PHOENIX`, `CREAM_GOLD`, `AURORA_VIOLET`, `PEACH_BERRY`,
 * `DEEP_COSMOS`, `MINT_MILK`, `MIDNIGHT_METEOR`) remain exposed as companion aliases and migrate
 * cleanly via [fromId].
 */
enum class StarPetSkin(
    val id: String,
    val labelZh: String,
    val shortNameZh: String,
    val speciesZh: String,
    val taglineZh: String,
    val starTopHex: Long,
    val starMidHex: Long,
    val starDeepHex: Long,
    val faceCreamHex: Long,
    val cheekBlushHex: Long,
    val cloakHex: Long,
    val accentHex: Long,
    val secondaryGlowHex: Long,
) {
    SPIRIT_FOX(
        id = "spirit_fox",
        labelZh = "灵狐 · 朔",
        shortNameZh = "朔",
        speciesZh = "3D 云尾灵狐",
        taglineZh = "3D 奶绒云尾小灵狐 · 冰川蓝柔光星尾",
        starTopHex = 0xFFFDFBF6,
        starMidHex = 0xFFECEAF5,
        starDeepHex = 0xFF2D355C,
        faceCreamHex = 0xFFFFFDF9,
        cheekBlushHex = 0xFFFF9FB5,
        cloakHex = 0xFF232948,
        accentHex = 0xFF5CE1FF,
        secondaryGlowHex = 0xFF9C89FF,
    ),
    CLOUD_CAPYBARA(
        id = "cloud_capybara",
        labelZh = "云豚 · 悠",
        shortNameZh = "悠",
        speciesZh = "3D 软绒云水豚",
        taglineZh = "3D 软绒云水豚 · 治愈松弛感",
        starTopHex = 0xFFFFF3DC,
        starMidHex = 0xFFE3B17B,
        starDeepHex = 0xFF9C6639,
        faceCreamHex = 0xFFFFF8EB,
        cheekBlushHex = 0xFFFFA58F,
        cloakHex = 0xFF6B4628,
        accentHex = 0xFFFFC857,
        secondaryGlowHex = 0xFF6EE2F5,
    ),
    OBSIDIAN_CAT(
        id = "obsidian_cat",
        labelZh = "玄猫 · 墨",
        shortNameZh = "墨",
        speciesZh = "3D 曜石玄猫",
        taglineZh = "3D 哑光曜石绒猫 · 琥珀青光全息目镜",
        starTopHex = 0xFF3E445C,
        starMidHex = 0xFF242838,
        starDeepHex = 0xFF131622,
        faceCreamHex = 0xFF2B3044,
        cheekBlushHex = 0xFF56E0FF,
        cloakHex = 0xFF1A1E2E,
        accentHex = 0xFFFFC14D,
        secondaryGlowHex = 0xFF4DE4FF,
    ),
    LUMINA_JELLY(
        id = "lumina_jelly",
        labelZh = "浮光水母 · 汐",
        shortNameZh = "汐",
        speciesZh = "3D 水晶浮光水母",
        taglineZh = "3D 磨砂幻彩水晶 · 柔光声波脉冲核",
        starTopHex = 0xFFE6FCFF,
        starMidHex = 0xFF88DFFF,
        starDeepHex = 0xFF4763E8,
        faceCreamHex = 0xFFF3FDFF,
        cheekBlushHex = 0xFFFFA1CF,
        cloakHex = 0xFF2E3F99,
        accentHex = 0xFF6EF5E5,
        secondaryGlowHex = 0xFFA68BFF,
    ),
    ;

    companion object {
        /** The 4 primary featured 3D studio companions showcased in the Muse gallery. */
        val FEATURED_SKINS: List<StarPetSkin> = listOf(
            SPIRIT_FOX,
            CLOUD_CAPYBARA,
            OBSIDIAN_CAT,
            LUMINA_JELLY,
        )

        // Legacy skin aliases preserved for 100% source/test compatibility
        val ORIGAMI_PHOENIX: StarPetSkin get() = CLOUD_CAPYBARA
        val CREAM_GOLD: StarPetSkin get() = SPIRIT_FOX
        val AURORA_VIOLET: StarPetSkin get() = LUMINA_JELLY
        val PEACH_BERRY: StarPetSkin get() = ORIGAMI_PHOENIX
        val DEEP_COSMOS: StarPetSkin get() = LUMINA_JELLY
        val MINT_MILK: StarPetSkin get() = SPIRIT_FOX
        val MIDNIGHT_METEOR: StarPetSkin get() = OBSIDIAN_CAT

        fun fromId(id: String?): StarPetSkin {
            val key = id?.trim()?.lowercase(Locale.ROOT).orEmpty()
            if (key.isEmpty()) return SPIRIT_FOX
            entries.firstOrNull {
                it.id.equals(key, ignoreCase = true) || it.name.equals(key, ignoreCase = true)
            }?.let { return it }
            return when (key) {
                "cream_gold", "mint_milk", "fox", "shuo", "灵狐", "朔" -> SPIRIT_FOX
                "cloud_capybara", "capybara", "you", "云豚", "水豚", "卡皮巴拉", "悠",
                "origami_phoenix", "peach_berry", "phoenix", "origami", "ling", "赤鸢", "翎",
                -> CLOUD_CAPYBARA
                "aurora_violet", "deep_cosmos", "jelly", "jellyfish", "xi", "水母", "汐" -> LUMINA_JELLY
                "midnight_meteor", "cat", "mo", "玄猫", "墨" -> OBSIDIAN_CAT
                else -> SPIRIT_FOX
            }
        }
    }
}

/** Optional sculptural accessories worn by the Muse Companion. */
enum class StarPetAccessory(val id: String, val labelZh: String) {
    NONE("none", "原初形态"),
    HALO_RING("halo", "星轨光环"),
    GEEK_HEADSET("headset", "全息护目/耳机"),
    STAR_CAPE("cape", "星幕披肩"),
    CROWN("crown", "微光冠冕"),
    ;

    companion object {
        fun fromId(id: String?): StarPetAccessory =
            entries.firstOrNull {
                it.id.equals(id?.trim(), ignoreCase = true) || it.name.equals(id?.trim(), ignoreCase = true)
            } ?: NONE
    }
}

@Serializable
enum class PetGoalCategory(val labelZh: String) {
    WORK("工作"),
    LIFE("生活"),
    STUDY("学习"),
    MONITOR("监控"),
}

@Serializable
enum class PetGoalStatus(val labelZh: String) {
    ACTIVE("进行中"),
    RUNNING("执行中"),
    COMPLETED("已完成"),
    PAUSED("已暂停"),
}

@Serializable
data class PetGoalStep(
    val id: String,
    val title: String,
    val done: Boolean = false,
)

@Serializable
data class PetGoal(
    val id: String,
    val title: String,
    val category: PetGoalCategory = PetGoalCategory.WORK,
    val steps: List<PetGoalStep> = emptyList(),
    val status: PetGoalStatus = PetGoalStatus.ACTIVE,
    val progress: Float = 0f,
    val linkedSchedule: String = "",
    val lastUpdateNote: String = "",
    val requiresExternalAction: Boolean = false,
    val createdAtMs: Long = 0L,
    val updatedAtMs: Long = 0L,
) {
    val categoryLabelZh: String get() = category.labelZh
    val completedStepsCount: Int get() = steps.count { it.done }
}

data class PetGoalPreset(
    val id: String,
    val title: String,
    val category: PetGoalCategory,
    val linkedSchedule: String,
    val steps: List<String>,
    val requiresExternalAction: Boolean = false,
)

@Serializable
enum class PetApprovalRisk(val labelZh: String) {
    MEDIUM("中风险"),
    HIGH("高风险"),
}

@Serializable
data class PetApprovalItem(
    val id: String,
    val actionTitle: String,
    val detail: String,
    val riskLevel: PetApprovalRisk = PetApprovalRisk.MEDIUM,
    val timestampMs: Long = 0L,
    val sourceGoalId: String? = null,
)

@Serializable
data class PetPermissions(
    val allowBackgroundTasks: Boolean = true,
    val allowProactiveNudges: Boolean = true,
    val allowCalendarContext: Boolean = false,
    val allowFileWorkspace: Boolean = false,
    val allowScreenAwareness: Boolean = false,
    val requireApprovalForExternalActions: Boolean = false,
)

@Serializable
enum class PetMessageRole {
    USER,
    COMPANION,
    SYSTEM,
}

@Serializable
data class PetQuickMessage(
    val id: String,
    val role: PetMessageRole,
    val text: String,
    val timestampMs: Long = 0L,
    val tag: String = "",
)

data class StarPetState(
    val name: String = DEFAULT_NAME,
    val skin: StarPetSkin = StarPetSkin.SPIRIT_FOX,
    val accessory: StarPetAccessory = StarPetAccessory.NONE,
    val mood: StarPetMood = StarPetMood.IDLE,
    val statusLine: String = StarPetMood.IDLE.bubbleFor(DEFAULT_NAME),
    val xp: Int = 20,
    val affinity: Int = 72,
    val energy: Int = 94,
    val tasksCompletedToday: Int = 0,
    val petCountToday: Int = 0,
    val floatingPetEnabled: Boolean = true,
    val lastInteractionMs: Long = 0L,
    val waterCupsToday: Int = 0,
    val focusMinutesToday: Int = 0,
    val focusEndsAtMs: Long = 0L,
    val focusDurationMin: Int = 25,
    val todayMoodLabel: String = "",
    val moodDiary: List<String> = emptyList(),
    val streakDays: Int = 1,
    val dayKey: String = "",
    // v9.6.0 Muse-Grade Living AI Companion extensions
    val goals: List<PetGoal> = emptyList(),
    val pendingApprovals: List<PetApprovalItem> = emptyList(),
    val permissions: PetPermissions = PetPermissions(),
    val voiceAmplitude: Float = 0f,
    val quickMessages: List<PetQuickMessage> = emptyList(),
    val proactiveBubble: String = "",
    val proactiveBubbleAtMs: Long = 0L,
) {
    val level: Int get() = (xp / 100 + 1).coerceIn(1, 99)
    val levelProgress: Float get() = (xp % 100) / 100f
    val waterGoalCups: Int get() = WATER_GOAL_CUPS
    val waterProgress: Float get() = (waterCupsToday.toFloat() / WATER_GOAL_CUPS.toFloat()).coerceIn(0f, 1f)
    val isFocusActive: Boolean get() = isFocusing()

    val activeGoalsCount: Int
        get() = goals.count { it.status == PetGoalStatus.ACTIVE || it.status == PetGoalStatus.RUNNING }

    val runningGoalsCount: Int
        get() = goals.count { it.status == PetGoalStatus.RUNNING }

    val completedGoalsCount: Int
        get() = goals.count { it.status == PetGoalStatus.COMPLETED }

    val hasPendingApproval: Boolean
        get() = pendingApprovals.isNotEmpty()

    fun isFocusing(nowMs: Long = System.currentTimeMillis()): Boolean = focusEndsAtMs > nowMs

    fun focusRemainingMs(nowMs: Long = System.currentTimeMillis()): Long =
        (focusEndsAtMs - nowMs).coerceAtLeast(0L)

    fun focusRemainingSeconds(nowMs: Long = System.currentTimeMillis()): Int =
        ((focusRemainingMs(nowMs) + 999L) / 1000L).toInt()

    fun focusProgress(nowMs: Long = System.currentTimeMillis()): Float {
        if (focusEndsAtMs <= 0L) return 0f
        val totalMs = (focusDurationMin.coerceAtLeast(1) * 60_000L).toFloat()
        val remMs = focusRemainingMs(nowMs).toFloat()
        if (remMs <= 0f) return 1f
        return (1f - remMs / totalMs).coerceIn(0f, 1f)
    }

    fun focusRemainingLabel(nowMs: Long = System.currentTimeMillis()): String {
        val totalSec = (focusRemainingMs(nowMs) + 999L) / 1000L
        val mins = totalSec / 60L
        val secs = totalSec % 60L
        return String.format(Locale.ROOT, "%02d:%02d", mins, secs)
    }

    /** Calm single-line Hero Stage status subtitle following Apple/Muse restraint. */
    fun liveHeroSubtitle(nowMs: Long = System.currentTimeMillis()): String = when {
        pendingApprovals.isNotEmpty() -> "等待授权 · ${pendingApprovals.size} 项外部操作待确认"
        isFocusing(nowMs) -> "心流专注守护中 · 剩余 ${focusRemainingLabel(nowMs)}"
        runningGoalsCount > 0 -> {
            val runningTitle = goals.firstOrNull { it.status == PetGoalStatus.RUNNING }?.title.orEmpty()
            if (runningTitle.isNotBlank()) "正在后台执行 · $runningTitle" else "正在后台执行任务…"
        }
        mood == StarPetMood.LISTENING -> "正在倾听你的语音指令…"
        mood == StarPetMood.THINKING -> "正在思考与编排步骤…"
        mood == StarPetMood.CELEBRATING -> "目标已达成 · 结果已归档"
        mood == StarPetMood.SLEEPING -> "夜间静息守护 · $activeGoalsCount 个活跃目标"
        activeGoalsCount > 0 -> "正在待命 · $activeGoalsCount 个活跃目标"
        else -> "安静待命中 · 随时唤我协助"
    }

    val titleZh: String
        get() = when {
            level >= 30 -> "星枢大管家"
            level >= 15 -> "首席协同伴侣"
            level >= 7 -> "自主执行伙伴"
            level >= 3 -> "星轨守护灵"
            else -> "初醒伴生灵"
        }

    companion object {
        const val DEFAULT_NAME = "灵狐 · 朔"
        const val WATER_GOAL_CUPS = 8
    }
}

/**
 * Pure-JVM zero-token command parser for pet care, mascot switching, accessories, rename,
 * hydration, focus sessions, and mood diary.
 * Strictly guards wardrobe/mascot changes behind explicit companion references so general
 * user requests like "换黑色手机壳", "戴蓝牙耳机", or "打开淘宝买一个耳机" are NEVER hijacked.
 */
object SolStarPetCommandParser {
    sealed interface PetCommand {
        data object PetHead : PetCommand
        data object FeedStardust : PetCommand
        data object DrinkWater : PetCommand
        data class StartFocus(val minutes: Int = 25) : PetCommand
        data object StopFocus : PetCommand
        data class LogMood(val label: String) : PetCommand
        data class ChangeSkin(val skin: StarPetSkin) : PetCommand
        data class ChangeAccessory(val accessory: StarPetAccessory) : PetCommand
        data class Rename(val newName: String) : PetCommand
        data class SetFloating(val enabled: Boolean) : PetCommand
    }

    private fun buildPetRefPattern(currentPetName: String): String {
        val clean = currentPetName.trim()
        val extras = if (clean.isNotBlank() && clean != StarPetState.DEFAULT_NAME) {
            "|${Regex.escape(clean)}"
        } else {
            ""
        }
        return "(?:灵狐\\s*·?\\s*朔|灵狐|云豚\\s*·?\\s*悠|云豚|水豚|卡皮巴拉|浮光水母|水母|玄猫|赤鸢|阿朔|灵宠|伴侣|小星人|星星人|阿比比|宠物|朔|悠|汐|墨|翎$extras)"
    }

    private fun hasExplicitPetRef(text: String, currentPetName: String): Boolean {
        val keywords = listOf(
            "灵狐", "云豚", "水豚", "卡皮巴拉", "浮光水母", "水母", "玄猫", "赤鸢",
            "灵宠", "伴侣", "小星人", "星星人", "阿比比", "宠物",
        )
        if (keywords.any { text.contains(it) }) return true
        val clean = currentPetName.trim()
        if (clean.isNotBlank() && text.contains(clean, ignoreCase = true)) return true
        return text == "朔" || text == "悠" ||
            text.contains("摸摸朔") || text.contains("喂朔") ||
            text.contains("把朔") || text.contains("给朔") ||
            text.contains("摸摸悠") || text.contains("喂悠") ||
            text.contains("把悠") || text.contains("给悠")
    }

    fun parse(raw: String, currentPetName: String = StarPetState.DEFAULT_NAME): PetCommand? {
        val t = raw.trim()
        if (t.length !in 2..48) return null
        val lower = t.lowercase(Locale.ROOT)
        val petRef = buildPetRefPattern(currentPetName)
        val hasPetRef = hasExplicitPetRef(t, currentPetName)

        // 1. Pet / pat head
        if (Regex("""^(?:摸摸|拍拍|rua|夸夸|抱抱|亲亲)\s*(?:$petRef|你).*$""", RegexOption.IGNORE_CASE).matches(t)) {
            return PetCommand.PetHead
        }

        // 2. Feed stardust (requires explicit pet ref or "星尘")
        if (Regex("""^(?:喂|给)\s*$petRef?\s*(?:吃|喂)?\s*(?:星尘|零食|糖果|星星|吃饭).*$""", RegexOption.IGNORE_CASE).matches(t) &&
            (hasPetRef || t.contains("星尘"))
        ) {
            return PetCommand.FeedStardust
        }

        // 3. Daily water check-in
        if (Regex(
                """^(?:$petRef[，,、\s]*)?(?:我)?(?:刚|刚刚|又)?(?:喝水打卡|打卡喝水|补水打卡|记录喝水|喝水\s*[+加]\s*[1一]|喝了(?:一|1)?杯水|喝了(?:点|口)?温?水|喝水(?:了|啦))$""",
                RegexOption.IGNORE_CASE,
            ).matches(t)
        ) {
            return PetCommand.DrinkWater
        }

        // 4. Stop Focus
        if (Regex(
                """^(?:$petRef[，,、\s]*)?(?:结束|停止|取消|退出|关闭)\s*(?:专注(?:模式|计时|陪伴)?|番茄钟)$""",
                RegexOption.IGNORE_CASE,
            ).matches(t)
        ) {
            return PetCommand.StopFocus
        }

        // 5. Start Focus
        val focusRegex = Regex(
            """^(?:$petRef[，,、\s]*)?(?:(开启|开始|启动|进入|来个|陪我)\s*)?(?:(\d{1,3})\s*(?:分钟|分)\s*)?(专注(模式|计时|陪伴)?|番茄钟)(?:\s*(\d{1,3})\s*(?:分钟|分))?$""",
            RegexOption.IGNORE_CASE,
        )
        val focusMatch = focusRegex.find(t)
        if (focusMatch != null && !t.contains("什么是") && !t.contains("怎么")) {
            val hasVerb = focusMatch.groupValues[1].isNotBlank()
            val minsStr = focusMatch.groupValues[2].ifBlank { focusMatch.groupValues[5] }
            val hasExplicitMode = focusMatch.groupValues[3] == "番茄钟" || focusMatch.groupValues[4].isNotBlank()
            if (hasVerb || minsStr.isNotBlank() || hasExplicitMode) {
                val mins = minsStr.toIntOrNull()?.coerceIn(1, 180) ?: 25
                return PetCommand.StartFocus(mins)
            }
        }

        // 6. Daily Mood Check-in
        val explicitMoodCheckIn = t.contains("心情打卡") || t.contains("记录心情") || t.contains("今日心情")
        val looksLikeTaskRequest = t.contains("帮我") || t.contains("打开") || t.contains("外卖") ||
            t.contains("买") || t.contains("搜") || t.contains("查") || t.contains("？") || t.contains("?")
        if (!looksLikeTaskRequest && (
                (hasPetRef && (t.contains("今天") || t.contains("现在") || t.contains("心情") || t.contains("感觉") || t.contains("觉得") || t.contains("好"))) ||
                    explicitMoodCheckIn
                )
        ) {
            val moodLabel = when {
                t.contains("灵感") || t.contains("创意") || t.contains("顿悟") || t.contains("爆发") -> "灵感爆发"
                t.contains("累") || t.contains("疲惫") || t.contains("困") || t.contains("辛苦") || t.contains("压力") || t.contains("烦") -> "有点小累"
                t.contains("平静") || t.contains("专注") || t.contains("安静") || t.contains("淡定") || t.contains("踏实") -> "平静专注"
                t.contains("开心") || t.contains("元气") || t.contains("高兴") || t.contains("快乐") || t.contains("超棒") || t.contains("棒极") -> "元气满满"
                else -> null
            }
            if (moodLabel != null) {
                return PetCommand.LogMood(moodLabel)
            }
        }

        // 7. Toggle floating pet
        if (Regex("""^(?:开启|打开|显示)\s*(?:桌面|悬浮)?\s*(?:$petRef|桌面宠物)$""", RegexOption.IGNORE_CASE).matches(t)) {
            return PetCommand.SetFloating(true)
        }
        if (Regex("""^(?:关闭|隐藏|收起)\s*(?:桌面|悬浮)?\s*(?:$petRef|桌面宠物)$""", RegexOption.IGNORE_CASE).matches(t)) {
            return PetCommand.SetFloating(false)
        }

        // 8. Mascot / skin switch — MUST have explicit pet reference!
        if (hasPetRef && !t.contains("手机壳") && !t.contains("壁纸") && !t.contains("主题") &&
            (t.contains("换") || t.contains("皮肤") || t.contains("颜色") || t.contains("形象") || t.contains("变成") || t.contains("切换"))
        ) {
            when {
                t.contains("水母") || t.contains("汐") || t.contains("紫") || lower.contains("aurora") ||
                    t.contains("蓝") || t.contains("深海") || t.contains("星空") ->
                    return PetCommand.ChangeSkin(StarPetSkin.LUMINA_JELLY)
                t.contains("玄猫") || t.contains("黑猫") || t.contains("墨") || t.contains("黑") ||
                    t.contains("暗夜") || t.contains("流星") ->
                    return PetCommand.ChangeSkin(StarPetSkin.OBSIDIAN_CAT)
                t.contains("云豚") || t.contains("水豚") || t.contains("卡皮巴拉") || t.contains("悠") ||
                    lower.contains("capybara") || t.contains("焦糖") || t.contains("暖棕") ->
                    return PetCommand.ChangeSkin(StarPetSkin.CLOUD_CAPYBARA)
                t.contains("赤鸢") || t.contains("折纸") || t.contains("翎") || t.contains("凤") ||
                    t.contains("桃") || t.contains("粉") || t.contains("草莓") || t.contains("红") ->
                    return PetCommand.ChangeSkin(StarPetSkin.ORIGAMI_PHOENIX)
                t.contains("灵狐") || t.contains("狐") || t.contains("朔") || t.contains("金") ||
                    t.contains("奶油") || t.contains("薄荷") || t.contains("绿") || t.contains("原版") || t.contains("默认") ->
                    return PetCommand.ChangeSkin(StarPetSkin.SPIRIT_FOX)
            }
        }

        // 9. Accessory change — MUST have explicit pet reference!
        if (hasPetRef && !t.contains("摘抄") && !t.contains("摘要") && !t.contains("蓝牙") &&
            (t.contains("戴") || t.contains("配饰") || t.contains("穿") || t.contains("摘"))
        ) {
            when {
                t.contains("摘") || t.contains("取下") || t.contains("原版") -> return PetCommand.ChangeAccessory(StarPetAccessory.NONE)
                t.contains("耳机") || t.contains("护目") -> return PetCommand.ChangeAccessory(StarPetAccessory.GEEK_HEADSET)
                t.contains("星环") || t.contains("光环") -> return PetCommand.ChangeAccessory(StarPetAccessory.HALO_RING)
                t.contains("斗篷") || t.contains("披风") || t.contains("披肩") -> return PetCommand.ChangeAccessory(StarPetAccessory.STAR_CAPE)
                t.contains("王冠") || t.contains("皇冠") || t.contains("冠冕") -> return PetCommand.ChangeAccessory(StarPetAccessory.CROWN)
            }
        }

        // 10. Rename
        val rename = Regex(
            """^(?:给|把)?$petRef(?:改名|取名|起名)(?:叫|为|成)\s*([\u4E00-\u9FFFA-Za-z0-9·\s]{1,12})$""",
            RegexOption.IGNORE_CASE,
        ).find(t)
        if (rename != null) {
            val candidate = rename.groupValues[1].trim()
            if (candidate.isNotEmpty()) {
                return PetCommand.Rename(candidate)
            }
        }

        return null
    }
}

/**
 * Persistent on-device Muse Living AI Companion Store:
 * - Goals & Autonomous Task Board with step checklists, progress tracking, schedules, and 1-tap presets
 * - Human-in-the-Loop Approval Guardrail before sensitive external actions
 * - Granular Privacy & Autonomy Permissions (`requireApprovalForExternalActions` defaults to `false`, payment-only policy)
 * - Real-time Voice RMS Amplitude resonance & Pomodoro Focus companion
 * - Quick Agent Chat Feed synced across Floating Mini Cockpit and Flagship Companion Sheet
 * - Full backward compatibility with all Sol Next v9.5 callers
 */
class SolStarPetStore internal constructor(
    private val prefs: SharedPreferences,
    private val appContext: Context? = null,
) {
    constructor(context: Context) : this(
        prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE),
        appContext = context.applicationContext,
    )

    private val petScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeGoalJobs = ConcurrentHashMap<String, Job>()

    @Volatile
    private var customLlmExecutor: (suspend (systemPrompt: String, userPrompt: String) -> Result<String>)? = null

    fun setLlmExecutor(executor: (suspend (systemPrompt: String, userPrompt: String) -> Result<String>)?) {
        customLlmExecutor = executor
    }

    private suspend fun executeCompanionLlm(
        systemPrompt: String,
        userPrompt: String,
        maxTokens: Int = 520,
    ): Result<String> {
        val override = customLlmExecutor
        if (override != null) {
            return runCatching { override(systemPrompt, userPrompt) }.getOrElse { Result.failure(it) }
        }
        val solApp = appContext as? ai.sol.next.SolNextApp
            ?: return Result.failure(IllegalStateException("伴侣执行环境未就绪"))
        if (!solApp.hasConfiguredModelApi()) {
            return Result.failure(IllegalStateException("尚未配置可用模型或登录账号，请先在设置中配置模型"))
        }
        return runCatching {
            val completion = solApp.mesh.chatDirect(
                messages = listOf(
                    ai.sol.next.core.net.SolMeshClient.ChatMessage(role = "system", content = systemPrompt),
                    ai.sol.next.core.net.SolMeshClient.ChatMessage(role = "user", content = userPrompt),
                ),
                maxTokens = maxTokens,
                reasoningEffort = "low",
            )
            val txt = completion.text.trim()
            if (txt.isBlank()) throw IllegalStateException("模型未返回有效文本")
            txt
        }
    }

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val mainHandler: Handler? = runCatching {
        Looper.getMainLooper()?.let { Handler(it) }
    }.getOrNull()

    private val transientResetRunnable = Runnable { decayTransientMoodIfStale() }
    private val focusCompleteRunnable = Runnable {
        val cur = _state.value
        if (cur.focusEndsAtMs > 0L && System.currentTimeMillis() >= cur.focusEndsAtMs) {
            stopFocus(completed = true)
        }
    }

    @Volatile
    private var transientMoodSetAtMs: Long = 0L

    private val _state = MutableStateFlow(load())
    val state: StateFlow<StarPetState> = _state.asStateFlow()

    init {
        val nowMs = System.currentTimeMillis()
        val cur = _state.value
        // Heal any stale RUNNING goals left behind by a previous killed process so they never stay stuck forever.
        if (cur.goals.any { it.status == PetGoalStatus.RUNNING }) {
            val healed = cur.goals.map { g ->
                if (g.status == PetGoalStatus.RUNNING) {
                    g.copy(status = PetGoalStatus.PAUSED, lastUpdateNote = "上次后台推进已中断，点击可继续推进", updatedAtMs = nowMs)
                } else {
                    g
                }
            }
            persistGoals(healed)
            _state.value = cur.copy(
                goals = healed,
                mood = if (cur.mood == StarPetMood.WORKING) restingMood() else cur.mood,
            )
        }
        if (cur.focusEndsAtMs > nowMs) {
            scheduleFocusCompletion(cur.focusEndsAtMs - nowMs)
        } else if (cur.focusEndsAtMs in 1L..nowMs) {
            stopFocus(completed = true)
        }
    }

    // =========================================================================
    // 1. Goals & Autonomous Task Board
    // =========================================================================

    fun addGoal(
        title: String,
        category: PetGoalCategory = PetGoalCategory.WORK,
        steps: List<String> = emptyList(),
        linkedSchedule: String = "",
        requiresExternalAction: Boolean = false,
    ): PetGoal {
        val nowMs = System.currentTimeMillis()
        rolloverDayAndEnergyIfNeeded(nowMs)
        val cleanTitle = title.trim().take(36).ifBlank { "未命名目标" }
        val stepItems = steps
            .map { it.trim().take(48) }
            .filter { it.isNotEmpty() }
            .ifEmpty { defaultStepsFor(cleanTitle, category) }
            .mapIndexed { index, stepTitle ->
                PetGoalStep(id = "step_${nowMs}_$index", title = stepTitle, done = false)
            }
        val goal = PetGoal(
            id = "goal_${UUID.randomUUID().toString().take(8)}",
            title = cleanTitle,
            category = category,
            steps = stepItems,
            status = PetGoalStatus.ACTIVE,
            progress = 0f,
            linkedSchedule = linkedSchedule.trim().take(24),
            lastUpdateNote = "目标已建立，随时可交由${_state.value.name}推进",
            requiresExternalAction = requiresExternalAction,
            createdAtMs = nowMs,
            updatedAtMs = nowMs,
        )
        val cur = _state.value
        val nextGoals = (listOf(goal) + cur.goals).take(MAX_GOALS)
        val bubble = "已添加目标「$cleanTitle」"
        val nextMessages = appendMessageList(
            cur.quickMessages,
            PetQuickMessage(
                id = newId("msg"),
                role = PetMessageRole.COMPANION,
                text = "已创建「$cleanTitle」（${category.labelZh}），包含 ${stepItems.size} 个执行步骤。",
                timestampMs = nowMs,
                tag = "新建目标",
            ),
        )
        persistGoals(nextGoals)
        persistQuickMessages(nextMessages)
        _state.value = cur.copy(
            goals = nextGoals,
            quickMessages = nextMessages,
            mood = if (cur.hasPendingApproval) StarPetMood.NEEDS_APPROVAL else StarPetMood.HAPPY,
            statusLine = bubble,
            proactiveBubble = if (cur.permissions.allowProactiveNudges) bubble else cur.proactiveBubble,
            proactiveBubbleAtMs = if (cur.permissions.allowProactiveNudges) nowMs else cur.proactiveBubbleAtMs,
            lastInteractionMs = nowMs,
        )
        if (!cur.hasPendingApproval) {
            scheduleTransientMoodReset(nowMs)
        }
        return goal
    }

    fun addPresetGoal(presetId: String): PetGoal? {
        val preset = GOAL_PRESETS.firstOrNull { it.id == presetId } ?: return null
        return addGoal(
            title = preset.title,
            category = preset.category,
            steps = preset.steps,
            linkedSchedule = preset.linkedSchedule,
            requiresExternalAction = preset.requiresExternalAction,
        )
    }

    @Synchronized
    fun toggleGoalStep(goalId: String, stepId: String): PetGoal? {
        val nowMs = System.currentTimeMillis()
        rolloverDayAndEnergyIfNeeded(nowMs)
        val cur = _state.value
        val target = cur.goals.firstOrNull { it.id == goalId } ?: return null
        if (target.steps.none { it.id == stepId }) return null
        // The user has taken over this goal. A late reply belongs to the old checklist.
        activeGoalJobs.remove(goalId)?.cancel()
        val updatedSteps = target.steps.map { step ->
            if (step.id == stepId) step.copy(done = !step.done) else step
        }
        val doneCount = updatedSteps.count { it.done }
        val progress = if (updatedSteps.isEmpty()) 0f else doneCount.toFloat() / updatedSteps.size.toFloat()
        val justCompleted = updatedSteps.isNotEmpty() && doneCount == updatedSteps.size
        val nextStatus = when {
            justCompleted -> PetGoalStatus.COMPLETED
            target.status == PetGoalStatus.COMPLETED -> PetGoalStatus.ACTIVE
            else -> target.status
        }
        val note = if (justCompleted) {
            "全部 ${updatedSteps.size} 项步骤已完成"
        } else {
            "已完成 $doneCount / ${updatedSteps.size} 项步骤"
        }
        val updatedGoal = target.copy(
            steps = updatedSteps,
            progress = progress,
            status = nextStatus,
            lastUpdateNote = note,
            updatedAtMs = nowMs,
        )
        val nextGoals = cur.goals.map { if (it.id == goalId) updatedGoal else it }
        persistGoals(nextGoals)

        if (justCompleted && target.status != PetGoalStatus.COMPLETED) {
            val nextXp = cur.xp + 24
            val nextAff = (cur.affinity + 4).coerceAtMost(100)
            val nextTasks = cur.tasksCompletedToday + 1
            val bubble = "目标「${updatedGoal.title}」全部达成 ✦"
            val nextMessages = appendMessageList(
                cur.quickMessages,
                PetQuickMessage(
                    id = newId("msg"),
                    role = PetMessageRole.COMPANION,
                    text = "目标「${updatedGoal.title}」已达成，已为你归档今日成果 ✦",
                    timestampMs = nowMs,
                    tag = "目标达成",
                ),
            )
            saveCoreCounters(nextXp, nextAff, cur.energy, nextTasks, cur.petCountToday, nowMs)
            persistQuickMessages(nextMessages)
            _state.value = cur.copy(
                goals = nextGoals,
                quickMessages = nextMessages,
                mood = if (cur.hasPendingApproval) StarPetMood.NEEDS_APPROVAL else StarPetMood.CELEBRATING,
                statusLine = bubble,
                proactiveBubble = if (cur.permissions.allowProactiveNudges) bubble else cur.proactiveBubble,
                proactiveBubbleAtMs = if (cur.permissions.allowProactiveNudges) nowMs else cur.proactiveBubbleAtMs,
                xp = nextXp,
                affinity = nextAff,
                tasksCompletedToday = nextTasks,
                lastInteractionMs = nowMs,
            )
            if (!cur.hasPendingApproval) {
                scheduleTransientMoodReset(nowMs)
            }
        } else {
            _state.value = cur.copy(
                goals = nextGoals,
                lastInteractionMs = nowMs,
            )
        }
        return updatedGoal
    }

    /**
     * Triggers autonomous execution for a goal.
     * Respects `permissions.allowBackgroundTasks` and `permissions.requireApprovalForExternalActions`!
     */
    @Synchronized
    fun triggerGoalRun(goalId: String, forceExternalApprovalCheck: Boolean = false): String {
        val nowMs = System.currentTimeMillis()
        rolloverDayAndEnergyIfNeeded(nowMs)
        val cur = _state.value
        val goal = cur.goals.firstOrNull { it.id == goalId } ?: return "未找到对应目标"

        if (!cur.permissions.allowBackgroundTasks) {
            val msg = "后台自主执行权限已关闭，请先在「形象与权限」中开启"
            val nextMessages = appendMessageList(
                cur.quickMessages,
                PetQuickMessage(
                    id = newId("msg"),
                    role = PetMessageRole.SYSTEM,
                    text = msg,
                    timestampMs = nowMs,
                    tag = "权限拦截",
                ),
            )
            persistQuickMessages(nextMessages)
            _state.value = cur.copy(
                quickMessages = nextMessages,
                statusLine = msg,
                lastInteractionMs = nowMs,
            )
            return msg
        }

        val needsExternalGuard = (goal.requiresExternalAction || forceExternalApprovalCheck) &&
            cur.permissions.requireApprovalForExternalActions
        if (needsExternalGuard) {
            val approval = requestApproval(
                actionTitle = "执行目标「${goal.title}」的外部操作",
                detail = "该目标可能读取日程/工作区或触发外部通知，确认授权后将由${cur.name}继续执行。",
                riskLevel = if (goal.category == PetGoalCategory.WORK) PetApprovalRisk.HIGH else PetApprovalRisk.MEDIUM,
                sourceGoalId = goal.id,
            )
            return "已发起安全授权确认：${approval.actionTitle}"
        }

        val nextStepIdx = goal.steps.indexOfFirst { !it.done }
        val stepNote = if (nextStepIdx >= 0) {
            "正在自主推进：${goal.steps[nextStepIdx].title}"
        } else {
            "正在汇总目标状态与结果"
        }
        val updatedGoal = goal.copy(
            status = PetGoalStatus.RUNNING,
            lastUpdateNote = stepNote,
            updatedAtMs = nowMs,
        )
        val nextGoals = cur.goals.map { if (it.id == goalId) updatedGoal else it }
        val bubble = "正在执行「${goal.title}」…"
        val nextMessages = appendMessageList(
            cur.quickMessages,
            PetQuickMessage(
                id = newId("msg"),
                role = PetMessageRole.COMPANION,
                text = "已启动「${goal.title}」：$stepNote",
                timestampMs = nowMs,
                tag = "自主执行",
            ),
        )
        persistGoals(nextGoals)
        persistQuickMessages(nextMessages)
        cancelTransientMoodReset()
        _state.value = cur.copy(
            goals = nextGoals,
            quickMessages = nextMessages,
            mood = if (cur.hasPendingApproval) StarPetMood.NEEDS_APPROVAL else StarPetMood.WORKING,
            statusLine = bubble,
            proactiveBubble = if (cur.permissions.allowProactiveNudges) bubble else cur.proactiveBubble,
            proactiveBubbleAtMs = if (cur.permissions.allowProactiveNudges) nowMs else cur.proactiveBubbleAtMs,
            lastInteractionMs = nowMs,
        )
        launchAutonomousGoalExecution(goalId)
        return stepNote
    }

    private fun launchAutonomousGoalExecution(goalId: String) {
        activeGoalJobs.remove(goalId)?.cancel()
        val job = petScope.launch(start=kotlinx.coroutines.CoroutineStart.LAZY) {
            val startState = _state.value
            val goal = startState.goals.firstOrNull { it.id == goalId } ?: return@launch
            val nextStep = goal.steps.firstOrNull { !it.done }
            val completedTitles = goal.steps.filter { it.done }.map { it.title }
            val systemPrompt = "你是用户的专属 AI 伴侣「${startState.name}」。请针对用户目标的当前步骤，直接产出一份简洁、结构化、马上可用的推进成果（中文，控制在 260 字以内，不要空喊口号）。"
            val userPrompt = buildString {
                append("目标名称：${goal.title}\n")
                append("目标分类：${goal.category.labelZh}\n")
                if (completedTitles.isNotEmpty()) {
                    append("已完成步骤：${completedTitles.joinToString("；")}\n")
                }
                if (nextStep != null) {
                    append("当前需要推进的步骤：${nextStep.title}\n")
                } else {
                    append("当前需要完成目标的最终复盘与结果总结。\n")
                }
                append("请直接给出本步骤的实质产出与下一步关键建议。")
            }
            val result = try {
                executeCompanionLlm(systemPrompt, userPrompt, maxTokens = 560)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Result.failure(t)
            }
            synchronized(this@SolStarPetStore) {
                if (activeGoalJobs[goalId] !== coroutineContext[Job]) return@launch
                val doneMs = System.currentTimeMillis()
                val cur = _state.value
                val latestGoal = cur.goals.firstOrNull { it.id == goalId } ?: return@launch
                // If the user paused or completed this goal manually while the LLM ran, respect their action.
                if (latestGoal.status != PetGoalStatus.RUNNING) return@launch

                result.fold(
                    onSuccess = { output ->
                        val updatedSteps = if (nextStep != null) {
                            latestGoal.steps.map { st -> if (st.id == nextStep.id) st.copy(done = true) else st }
                        } else {
                            latestGoal.steps.map { it.copy(done = true) }
                        }
                        val allDone = updatedSteps.isEmpty() || updatedSteps.all { it.done }
                        val newProgress = if (updatedSteps.isEmpty()) 1f
                        else updatedSteps.count { it.done }.toFloat() / updatedSteps.size.toFloat()
                        val snippet = output.replace('\n', ' ').trim().take(48)
                        val finishedGoal = latestGoal.copy(
                            steps = updatedSteps,
                            status = if (allDone) PetGoalStatus.COMPLETED else PetGoalStatus.ACTIVE,
                            progress = newProgress,
                            lastUpdateNote = if (allDone) "已完成：$snippet" else "已推进「${nextStep?.title.orEmpty()}」：$snippet",
                            updatedAtMs = doneMs,
                        )
                        val nextGoals = cur.goals.map { if (it.id == goalId) finishedGoal else it }
                        val msgTag = if (allDone) "目标已完成" else "步骤推进"
                        val msgText = buildString {
                            append("【${finishedGoal.title}")
                            if (nextStep != null && !allDone) append(" · ${nextStep.title}")
                            append("】\n")
                            append(output.take(420))
                        }
                        val nextMessages = appendMessageList(
                            cur.quickMessages,
                            PetQuickMessage(
                                id = newId("msg"),
                                role = PetMessageRole.COMPANION,
                                text = msgText,
                                timestampMs = doneMs,
                                tag = msgTag,
                            ),
                        )
                        val nextXp = cur.xp + if (allDone) 28 else 12
                        val nextAff = (cur.affinity + if (allDone) 5 else 2).coerceAtMost(100)
                        val nextTasks = cur.tasksCompletedToday + if (allDone) 1 else 0
                        persistGoals(nextGoals)
                        persistQuickMessages(nextMessages)
                        saveCoreCounters(nextXp, nextAff, cur.energy, nextTasks, cur.petCountToday, doneMs)
                        val stillRunning = nextGoals.any { it.status == PetGoalStatus.RUNNING }
                        val nextMood = when {
                            cur.hasPendingApproval -> StarPetMood.NEEDS_APPROVAL
                            stillRunning -> StarPetMood.WORKING
                            allDone -> StarPetMood.CELEBRATING
                            else -> StarPetMood.HAPPY
                        }
                        val bubble = if (allDone) "目标「${finishedGoal.title}」已推进完成 ✦" else "已推进「${finishedGoal.title}」下一步 ✦"
                        _state.value = cur.copy(
                            goals = nextGoals,
                            quickMessages = nextMessages,
                            mood = nextMood,
                            statusLine = bubble,
                            proactiveBubble = if (cur.permissions.allowProactiveNudges) bubble else cur.proactiveBubble,
                            proactiveBubbleAtMs = if (cur.permissions.allowProactiveNudges) doneMs else cur.proactiveBubbleAtMs,
                            xp = nextXp,
                            affinity = nextAff,
                            tasksCompletedToday = nextTasks,
                            lastInteractionMs = doneMs,
                        )
                        if (!stillRunning && !cur.hasPendingApproval) {
                            scheduleTransientMoodReset(doneMs)
                        }
                    },
                    onFailure = { err ->
                        val reason = err.message?.trim().orEmpty().ifBlank { "网络或模型暂不可用" }.take(80)
                        val failedGoal = latestGoal.copy(
                            status = PetGoalStatus.PAUSED,
                            lastUpdateNote = "推进失败：$reason",
                            updatedAtMs = doneMs,
                        )
                        val nextGoals = cur.goals.map { if (it.id == goalId) failedGoal else it }
                        val nextMessages = appendMessageList(
                            cur.quickMessages,
                            PetQuickMessage(
                                id = newId("msg"),
                                role = PetMessageRole.SYSTEM,
                                text = "目标「${latestGoal.title}」自动推进未完成：$reason",
                                timestampMs = doneMs,
                                tag = "执行未完成",
                            ),
                        )
                        persistGoals(nextGoals)
                        persistQuickMessages(nextMessages)
                        val stillRunning = nextGoals.any { it.status == PetGoalStatus.RUNNING }
                        val nextMood = when {
                            cur.hasPendingApproval -> StarPetMood.NEEDS_APPROVAL
                            stillRunning -> StarPetMood.WORKING
                            cur.isFocusing(doneMs) -> StarPetMood.FOCUSING
                            else -> StarPetMood.ERROR
                        }
                        _state.value = cur.copy(
                            goals = nextGoals,
                            quickMessages = nextMessages,
                            mood = nextMood,
                            statusLine = "推进未完成：${reason.take(28)}",
                            lastInteractionMs = doneMs,
                        )
                        if (!stillRunning && !cur.hasPendingApproval) {
                            scheduleTransientMoodReset(doneMs)
                        }
                    },
                )
            }
        }
        activeGoalJobs[goalId] = job
        job.invokeOnCompletion { activeGoalJobs.remove(goalId, job) }
        job.start()
    }

    @Synchronized
    fun completeGoal(goalId: String, note: String = ""): PetGoal? {
        val nowMs = System.currentTimeMillis()
        rolloverDayAndEnergyIfNeeded(nowMs)
        val cur = _state.value
        val goal = cur.goals.firstOrNull { it.id == goalId } ?: return null
        val doneSteps = goal.steps.map { it.copy(done = true) }
        val cleanNote = note.trim().ifBlank { "已完成并归档今日成果" }
        val updated = goal.copy(
            steps = doneSteps,
            status = PetGoalStatus.COMPLETED,
            progress = 1f,
            lastUpdateNote = cleanNote,
            updatedAtMs = nowMs,
        )
        val nextGoals = cur.goals.map { if (it.id == goalId) updated else it }
        val alreadyCompleted = goal.status == PetGoalStatus.COMPLETED
        val nextXp = cur.xp + if (alreadyCompleted) 0 else 28
        val nextAff = (cur.affinity + if (alreadyCompleted) 0 else 5).coerceAtMost(100)
        val nextTasks = cur.tasksCompletedToday + if (alreadyCompleted) 0 else 1
        val bubble = "目标「${updated.title}」已完成 ✦"
        val nextMessages = appendMessageList(
            cur.quickMessages,
            PetQuickMessage(
                id = newId("msg"),
                role = PetMessageRole.COMPANION,
                text = "已完成目标「${updated.title}」：$cleanNote ✦",
                timestampMs = nowMs,
                tag = "目标达成",
            ),
        )
        persistGoals(nextGoals)
        persistQuickMessages(nextMessages)
        saveCoreCounters(nextXp, nextAff, cur.energy, nextTasks, cur.petCountToday, nowMs)
        _state.value = cur.copy(
            goals = nextGoals,
            quickMessages = nextMessages,
            mood = if (cur.hasPendingApproval) StarPetMood.NEEDS_APPROVAL else StarPetMood.CELEBRATING,
            statusLine = bubble,
            proactiveBubble = if (cur.permissions.allowProactiveNudges) bubble else cur.proactiveBubble,
            proactiveBubbleAtMs = if (cur.permissions.allowProactiveNudges) nowMs else cur.proactiveBubbleAtMs,
            xp = nextXp,
            affinity = nextAff,
            tasksCompletedToday = nextTasks,
            lastInteractionMs = nowMs,
        )
        if (!cur.hasPendingApproval) {
            scheduleTransientMoodReset(nowMs)
        }
        return updated
    }

    fun pauseGoal(goalId: String): PetGoal? {
        activeGoalJobs.remove(goalId)?.cancel()
        val nowMs = System.currentTimeMillis()
        val cur = _state.value
        val goal = cur.goals.firstOrNull { it.id == goalId } ?: return null
        val updated = goal.copy(
            status = PetGoalStatus.PAUSED,
            lastUpdateNote = "已暂停，可随时恢复执行",
            updatedAtMs = nowMs,
        )
        val nextGoals = cur.goals.map { if (it.id == goalId) updated else it }
        persistGoals(nextGoals)
        val hasRunning = nextGoals.any { it.status == PetGoalStatus.RUNNING }
        val nextMood = when {
            cur.hasPendingApproval -> StarPetMood.NEEDS_APPROVAL
            cur.isFocusing(nowMs) -> StarPetMood.FOCUSING
            hasRunning -> StarPetMood.WORKING
            cur.mood == StarPetMood.WORKING -> restingMood()
            else -> cur.mood
        }
        _state.value = cur.copy(
            goals = nextGoals,
            mood = nextMood,
            lastInteractionMs = nowMs,
        )
        return updated
    }

    fun removeGoal(goalId: String): Boolean {
        activeGoalJobs.remove(goalId)?.cancel()
        val cur = _state.value
        val nextGoals = cur.goals.filterNot { it.id == goalId }
        if (nextGoals.size == cur.goals.size) return false
        persistGoals(nextGoals)
        _state.value = cur.copy(goals = nextGoals)
        return true
    }

    // =========================================================================
    // 2. Human-in-the-Loop Approval Guardrail
    // =========================================================================

    fun requestApproval(
        actionTitle: String,
        detail: String,
        riskLevel: PetApprovalRisk = PetApprovalRisk.MEDIUM,
        sourceGoalId: String? = null,
    ): PetApprovalItem {
        val nowMs = System.currentTimeMillis()
        rolloverDayAndEnergyIfNeeded(nowMs)
        val cur = _state.value
        val item = PetApprovalItem(
            id = "appr_${UUID.randomUUID().toString().take(8)}",
            actionTitle = actionTitle.trim().take(48).ifBlank { "外部敏感操作确认" },
            detail = detail.trim().take(160).ifBlank { "请核对操作详情后决定是否放行。" },
            riskLevel = riskLevel,
            timestampMs = nowMs,
            sourceGoalId = sourceGoalId,
        )
        val nextApprovals = (listOf(item) + cur.pendingApprovals).take(MAX_APPROVALS)
        val bubble = "待你确认：${item.actionTitle}"
        val nextMessages = appendMessageList(
            cur.quickMessages,
            PetQuickMessage(
                id = newId("msg"),
                role = PetMessageRole.SYSTEM,
                text = "【${riskLevel.labelZh}确认】${item.actionTitle} — ${item.detail}",
                timestampMs = nowMs,
                tag = "安全审批",
            ),
        )
        persistApprovals(nextApprovals)
        persistQuickMessages(nextMessages)
        cancelTransientMoodReset()
        _state.value = cur.copy(
            pendingApprovals = nextApprovals,
            quickMessages = nextMessages,
            mood = StarPetMood.NEEDS_APPROVAL,
            statusLine = bubble,
            proactiveBubble = bubble,
            proactiveBubbleAtMs = nowMs,
            lastInteractionMs = nowMs,
        )
        return item
    }

    fun approveAction(id: String): PetApprovalItem? {
        val nowMs = System.currentTimeMillis()
        rolloverDayAndEnergyIfNeeded(nowMs)
        val cur = _state.value
        val item = cur.pendingApprovals.firstOrNull { it.id == id } ?: return null
        val remaining = cur.pendingApprovals.filterNot { it.id == id }
        val nextGoals = if (item.sourceGoalId != null) {
            cur.goals.map { g ->
                if (g.id == item.sourceGoalId) {
                    g.copy(
                        status = PetGoalStatus.RUNNING,
                        lastUpdateNote = "已获用户授权，正在继续执行",
                        updatedAtMs = nowMs,
                    )
                } else {
                    g
                }
            }
        } else {
            cur.goals
        }
        val bubble = "已授权放行「${item.actionTitle}」"
        val nextMessages = appendMessageList(
            cur.quickMessages,
            PetQuickMessage(
                id = newId("msg"),
                role = PetMessageRole.COMPANION,
                text = "已收到你的授权，正在执行「${item.actionTitle}」。",
                timestampMs = nowMs,
                tag = "已批准",
            ),
        )
        persistApprovals(remaining)
        if (nextGoals !== cur.goals) persistGoals(nextGoals)
        persistQuickMessages(nextMessages)
        val nextMood = when {
            remaining.isNotEmpty() -> StarPetMood.NEEDS_APPROVAL
            item.sourceGoalId != null || nextGoals.any { it.status == PetGoalStatus.RUNNING } -> StarPetMood.WORKING
            cur.isFocusing(nowMs) -> StarPetMood.FOCUSING
            else -> StarPetMood.HAPPY
        }
        _state.value = cur.copy(
            pendingApprovals = remaining,
            goals = nextGoals,
            quickMessages = nextMessages,
            mood = nextMood,
            statusLine = bubble,
            proactiveBubble = if (cur.permissions.allowProactiveNudges) bubble else cur.proactiveBubble,
            proactiveBubbleAtMs = if (cur.permissions.allowProactiveNudges) nowMs else cur.proactiveBubbleAtMs,
            lastInteractionMs = nowMs,
        )
        if (nextMood == StarPetMood.HAPPY) {
            scheduleTransientMoodReset(nowMs)
        }
        if (item.sourceGoalId != null) {
            launchAutonomousGoalExecution(item.sourceGoalId)
        }
        return item
    }

    fun rejectAction(id: String, reason: String = ""): PetApprovalItem? {
        val nowMs = System.currentTimeMillis()
        rolloverDayAndEnergyIfNeeded(nowMs)
        val cur = _state.value
        val item = cur.pendingApprovals.firstOrNull { it.id == id } ?: return null
        val remaining = cur.pendingApprovals.filterNot { it.id == id }
        val nextGoals = if (item.sourceGoalId != null) {
            cur.goals.map { g ->
                if (g.id == item.sourceGoalId) {
                    g.copy(
                        status = PetGoalStatus.PAUSED,
                        lastUpdateNote = reason.trim().ifBlank { "用户已拒绝外部执行，任务已安全暂停" },
                        updatedAtMs = nowMs,
                    )
                } else {
                    g
                }
            }
        } else {
            cur.goals
        }
        val bubble = "已拦截操作「${item.actionTitle}」"
        val nextMessages = appendMessageList(
            cur.quickMessages,
            PetQuickMessage(
                id = newId("msg"),
                role = PetMessageRole.COMPANION,
                text = "已安全取消「${item.actionTitle}」，未执行任何外部变更。",
                timestampMs = nowMs,
                tag = "已拒绝",
            ),
        )
        persistApprovals(remaining)
        if (nextGoals !== cur.goals) persistGoals(nextGoals)
        persistQuickMessages(nextMessages)
        val nextMood = when {
            remaining.isNotEmpty() -> StarPetMood.NEEDS_APPROVAL
            cur.isFocusing(nowMs) -> StarPetMood.FOCUSING
            nextGoals.any { it.status == PetGoalStatus.RUNNING } -> StarPetMood.WORKING
            else -> restingMood()
        }
        _state.value = cur.copy(
            pendingApprovals = remaining,
            goals = nextGoals,
            quickMessages = nextMessages,
            mood = nextMood,
            statusLine = bubble,
            proactiveBubble = if (cur.permissions.allowProactiveNudges) bubble else cur.proactiveBubble,
            proactiveBubbleAtMs = if (cur.permissions.allowProactiveNudges) nowMs else cur.proactiveBubbleAtMs,
            lastInteractionMs = nowMs,
        )
        return item
    }

    // =========================================================================
    // 3. Granular Privacy & Autonomy Permissions
    // =========================================================================

    fun setPermissions(permissions: PetPermissions) {
        val cur = _state.value
        persistPermissions(permissions)
        _state.value = cur.copy(permissions = permissions)
    }

    fun updatePermissions(transform: (PetPermissions) -> PetPermissions): PetPermissions {
        val next = transform(_state.value.permissions)
        setPermissions(next)
        return next
    }

    // =========================================================================
    // 4. Real-Time Voice RMS Resonance & Quick Companion Chat Feed
    // =========================================================================

    /** Live audio RMS amplitude (0f..1f) driving avatar mouth, liquid tail, dome core & wing glow. */
    fun updateVoiceAmplitude(rms: Float) {
        val clamped = rms.coerceIn(0f, 1f)
        val cur = _state.value
        if (cur.voiceAmplitude != clamped) {
            _state.value = cur.copy(voiceAmplitude = clamped)
        }
    }

    /**
     * Drives real-time 3D companion empathy directly from SenseVoice-Small ASR emotion tokens
     * (e.g. `HAPPY`, `<|HAPPY|>`, `SAD`, `<|SAD|>`, `ANGRY`, `<|ANGRY|>`, `<|Laughter|>`).
     * Returns the empathetic bubble text when an emotion triggered a reaction, or `null` for neutral/unknown.
     */
    fun petEmotionFromAsr(emotionTag: String): String? {
        val normalized = emotionTag
            .replace("<|", " ")
            .replace("|>", " ")
            .trim()
            .uppercase(Locale.ROOT)
        if (normalized.isEmpty() || normalized == "NEUTRAL" || normalized == "EMO_UNKNOWN") {
            return null
        }
        val nowMs = System.currentTimeMillis()
        rolloverDayAndEnergyIfNeeded(nowMs)
        val cur = _state.value

        val matched: Pair<StarPetMood, String>? = when {
            normalized.contains("EXCITED") || normalized.contains("LAUGHTER") || normalized.contains("CELEBRAT") -> {
                val targetMood = if (cur.hasPendingApproval) StarPetMood.NEEDS_APPROVAL else StarPetMood.CELEBRATING
                targetMood to "听起来超开心呀，${cur.name}为你欢呼 ✦"
            }
            normalized.contains("HAPPY") || normalized.contains("JOY") || normalized.contains("SURPRISED") -> {
                val targetMood = if (cur.hasPendingApproval) StarPetMood.NEEDS_APPROVAL else StarPetMood.HAPPY
                targetMood to "听出你好心情啦，${cur.name}也跟着开心 ✦"
            }
            normalized.contains("SAD") || normalized.contains("CRY") || normalized.contains("FEARFUL") -> {
                val targetMood = when {
                    cur.hasPendingApproval -> StarPetMood.NEEDS_APPROVAL
                    cur.isFocusing(nowMs) -> StarPetMood.FOCUSING
                    else -> StarPetMood.LISTENING
                }
                targetMood to "我在呢，慢慢说，随时陪着你"
            }
            normalized.contains("ANGRY") || normalized.contains("FRUSTRAT") || normalized.contains("DISGUST") -> {
                val targetMood = when {
                    cur.hasPendingApproval -> StarPetMood.NEEDS_APPROVAL
                    cur.isFocusing(nowMs) -> StarPetMood.FOCUSING
                    else -> StarPetMood.IDLE
                }
                targetMood to "深呼吸，交给我来帮你搞定"
            }
            else -> null
        }
        if (matched == null) return null

        val (nextMood, bubble) = matched
        _state.value = cur.copy(
            mood = nextMood,
            statusLine = bubble,
            proactiveBubble = if (cur.permissions.allowProactiveNudges) bubble else cur.proactiveBubble,
            proactiveBubbleAtMs = if (cur.permissions.allowProactiveNudges) nowMs else cur.proactiveBubbleAtMs,
            lastInteractionMs = nowMs,
        )
        if (nextMood == StarPetMood.HAPPY || nextMood == StarPetMood.CELEBRATING) {
            scheduleTransientMoodReset(nowMs)
        }
        return bubble
    }

    fun clearProactiveBubble() {
        val cur = _state.value
        if (cur.proactiveBubble.isNotEmpty()) {
            _state.value = cur.copy(proactiveBubble = "")
        }
    }

    fun appendCompanionMessage(text: String, tag: String = ""): PetQuickMessage {
        val nowMs = System.currentTimeMillis()
        val cur = _state.value
        val msg = PetQuickMessage(
            id = newId("msg"),
            role = PetMessageRole.COMPANION,
            text = text.trim().take(240),
            timestampMs = nowMs,
            tag = tag.trim().take(16),
        )
        val nextMessages = appendMessageList(cur.quickMessages, msg)
        persistQuickMessages(nextMessages)
        _state.value = cur.copy(
            quickMessages = nextMessages,
            proactiveBubble = if (cur.permissions.allowProactiveNudges) msg.text.take(44) else cur.proactiveBubble,
            proactiveBubbleAtMs = if (cur.permissions.allowProactiveNudges) nowMs else cur.proactiveBubbleAtMs,
            lastInteractionMs = nowMs,
        )
        return msg
    }

    /**
     * Submits a prompt from the Floating Mini Cockpit or Companion Sheet inline box.
     * Routes zero-token local pet commands, goal creation, approval decisions, and status reports
     * seamlessly with structured replies.
     */
    fun submitQuickPrompt(rawText: String): PetQuickMessage {
        val clean = rawText.trim().take(160)
        val nowMs = System.currentTimeMillis()
        if (clean.isEmpty()) {
            return PetQuickMessage(
                id = newId("msg"),
                role = PetMessageRole.COMPANION,
                text = "你可以直接输入指令，例如「开启25分钟专注」或「新建目标 整理周报」。",
                timestampMs = nowMs,
                tag = "提示",
            )
        }
        rolloverDayAndEnergyIfNeeded(nowMs)
        val curBefore = _state.value
        val userMsg = PetQuickMessage(
            id = newId("msg"),
            role = PetMessageRole.USER,
            text = clean,
            timestampMs = nowMs,
        )
        val withUser = appendMessageList(curBefore.quickMessages, userMsg)
        persistQuickMessages(withUser)
        _state.value = curBefore.copy(quickMessages = withUser, lastInteractionMs = nowMs)

        // 1. Check built-in zero-token pet commands (care, water, focus, mood, skin, accessory, rename)
        val cmdReply = tryHandleCommand(clean)
        if (cmdReply != null) {
            return appendCompanionMessage(cmdReply, tag = "即时响应")
        }

        // 2. Quick approval decision via text
        val firstApproval = _state.value.pendingApprovals.firstOrNull()
        if (firstApproval != null && (clean == "批准" || clean == "同意" || clean == "确认放行")) {
            approveAction(firstApproval.id)
            return _state.value.quickMessages.last()
        }
        if (firstApproval != null && (clean == "拒绝" || clean == "取消操作" || clean == "拦截")) {
            rejectAction(firstApproval.id)
            return _state.value.quickMessages.last()
        }

        // 3. Quick goal creation ("新建目标 xxx" / "添加目标 xxx")
        val goalMatch = Regex("""^(?:新建|添加|创建|设定)目标[：:\s]+(.{2,36})$""").find(clean)
        if (goalMatch != null) {
            val goalTitle = goalMatch.groupValues[1].trim()
            val category = inferCategory(goalTitle)
            addGoal(title = goalTitle, category = category)
            return _state.value.quickMessages.last()
        }

        // 4. Status / brief summary
        if (clean.contains("状态") || clean.contains("汇报") || clean.contains("进度") || clean.contains("目标")) {
            val s = _state.value
            val summary = buildString {
                append("${s.name}当前${s.mood.labelZh}：")
                append("活跃目标 ${s.activeGoalsCount} 个，已完成 ${s.completedGoalsCount} 个")
                if (s.hasPendingApproval) append("，另有 ${s.pendingApprovals.size} 项操作等待确认")
                if (s.isFocusing(nowMs)) append("，专注剩余 ${s.focusRemainingLabel(nowMs)}")
                append("。")
            }
            return appendCompanionMessage(summary, tag = "伴侣汇报")
        }

        // 5. Real companion LLM reply (replaces static canned response with live model inference)
        val cur = _state.value
        val placeholderId = newId("msg")
        val pendingMsg = PetQuickMessage(
            id = placeholderId,
            role = PetMessageRole.COMPANION,
            text = "正在思考回复…",
            timestampMs = nowMs,
            tag = "实时对话",
        )
        val pendingMessages = appendMessageList(cur.quickMessages, pendingMsg)
        persistQuickMessages(pendingMessages)
        _state.value = cur.copy(
            quickMessages = pendingMessages,
            mood = if (cur.hasPendingApproval) StarPetMood.NEEDS_APPROVAL else StarPetMood.THINKING,
            statusLine = "正在思考：${clean.take(20)}",
            lastInteractionMs = nowMs,
        )

        val recentContext = cur.quickMessages.takeLast(6).joinToString("\n") { m ->
            val who = when (m.role) {
                PetMessageRole.USER -> "用户"
                PetMessageRole.COMPANION -> cur.name
                PetMessageRole.SYSTEM -> "系统"
            }
            "$who: ${m.text.take(120)}"
        }
        val activeGoalsSummary = cur.goals
            .filter { it.status != PetGoalStatus.COMPLETED }
            .take(4)
            .joinToString("；") { "${it.title}(${(it.progress * 100).toInt()}%)" }

        petScope.launch {
            val sysPrompt = buildString {
                append("你是用户的 3D 伴生 AI 灵宠「${cur.name}」（形象：${cur.skin.labelZh}）。")
                append("请用温暖、聪明、简练的中文直接回答用户的问题或给出现实可执行的建议，长度控制在 180 字以内。")
                if (activeGoalsSummary.isNotBlank()) {
                    append("\n当前活跃目标：$activeGoalsSummary")
                }
            }
            val userPrompt = if (recentContext.isNotBlank()) {
                "最近对话上下文：\n$recentContext\n\n用户最新消息：$clean"
            } else {
                clean
            }
            val result = try {
                executeCompanionLlm(sysPrompt, userPrompt, maxTokens = 360)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Result.failure(t)
            }
            val replyNow = System.currentTimeMillis()
            val latest = _state.value
            result.fold(
                onSuccess = { aiReply ->
                    val trimmedReply = aiReply.take(480)
                    val finalMsg = PetQuickMessage(
                        id = placeholderId,
                        role = PetMessageRole.COMPANION,
                        text = trimmedReply,
                        timestampMs = replyNow,
                        tag = "伴侣回复",
                    )
                    val updatedList = latest.quickMessages.map { if (it.id == placeholderId) finalMsg else it }
                    val nextXp = latest.xp + 2
                    persistQuickMessages(updatedList)
                    saveCoreCounters(nextXp, latest.affinity, latest.energy, latest.tasksCompletedToday, latest.petCountToday, replyNow)
                    val bubble = trimmedReply.replace('\n', ' ').take(34)
                    val stillWorking = latest.goals.any { it.status == PetGoalStatus.RUNNING }
                    val nextMood = when {
                        latest.hasPendingApproval -> StarPetMood.NEEDS_APPROVAL
                        stillWorking -> StarPetMood.WORKING
                        latest.isFocusing(replyNow) -> StarPetMood.FOCUSING
                        else -> StarPetMood.HAPPY
                    }
                    _state.value = latest.copy(
                        quickMessages = updatedList,
                        mood = nextMood,
                        statusLine = bubble,
                        proactiveBubble = if (latest.permissions.allowProactiveNudges) bubble else latest.proactiveBubble,
                        proactiveBubbleAtMs = if (latest.permissions.allowProactiveNudges) replyNow else latest.proactiveBubbleAtMs,
                        xp = nextXp,
                        lastInteractionMs = replyNow,
                    )
                    if (nextMood == StarPetMood.HAPPY) {
                        scheduleTransientMoodReset(replyNow)
                    }
                },
                onFailure = { err ->
                    val reason = err.message?.trim().orEmpty().ifBlank { "模型服务暂不可用" }.take(80)
                    val errMsg = PetQuickMessage(
                        id = placeholderId,
                        role = PetMessageRole.SYSTEM,
                        text = "暂时无法联网回复：$reason。你也可使用离线指令如「新建目标 …」「开启 25 分钟专注」「汇报状态」。",
                        timestampMs = replyNow,
                        tag = "连接提示",
                    )
                    val updatedList = latest.quickMessages.map { if (it.id == placeholderId) errMsg else it }
                    persistQuickMessages(updatedList)
                    val stillWorking = latest.goals.any { it.status == PetGoalStatus.RUNNING }
                    val nextMood = when {
                        latest.hasPendingApproval -> StarPetMood.NEEDS_APPROVAL
                        stillWorking -> StarPetMood.WORKING
                        latest.isFocusing(replyNow) -> StarPetMood.FOCUSING
                        else -> restingMood()
                    }
                    _state.value = latest.copy(
                        quickMessages = updatedList,
                        mood = nextMood,
                        statusLine = "暂未连上模型：${reason.take(24)}",
                        lastInteractionMs = replyNow,
                    )
                },
            )
        }
        return pendingMsg
    }

    // =========================================================================
    // 5. Circadian Rhythm, Mood Machine, Focus Timer & Core Interactions
    // =========================================================================

    fun circadianGreeting(
        name: String = _state.value.name,
        now: LocalTime = LocalTime.now(),
    ): String {
        val clean = name.trim().ifBlank { StarPetState.DEFAULT_NAME }
        return when {
            isLateNight(now) -> "夜深了，${clean}已切换夜间低耗守护，早点休息"
            now.hour in 6..10 -> "早安，${clean}已就位，今日目标与早报随时可启 ✦"
            now.hour in 11..13 -> "午安，记得补水小憩，${clean}正在安静守候 ✦"
            now.hour in 14..17 -> "下午好，需要${clean}陪你开启一段专注或跟进任务吗？"
            else -> "晚上好，辛苦一天了，${clean}随时陪你复盘收尾 ✦"
        }
    }

    private fun isLateNight(now: LocalTime = LocalTime.now()): Boolean =
        (now.hour == 23 && now.minute >= 30) || now.hour < 6

    private fun restingMood(now: LocalTime = LocalTime.now()): StarPetMood =
        if (isLateNight(now)) StarPetMood.SLEEPING else StarPetMood.IDLE

    /**
     * Smoothly returns stale `HAPPY` / `CELEBRATING` / `THINKING` / `ERROR` transient moods back to
     * `NEEDS_APPROVAL`, `FOCUSING`, `WORKING`, or circadian `IDLE` / `SLEEPING`.
     */
    fun decayTransientMoodIfStale(nowMs: Long = System.currentTimeMillis()): Boolean {
        rolloverDayAndEnergyIfNeeded(nowMs)
        val cur = _state.value
        if (cur.focusEndsAtMs in 1L..nowMs) {
            stopFocus(completed = true)
            return true
        }
        val nowTime = LocalTime.now()
        val restMood = restingMood(nowTime)
        val isTransient = cur.mood == StarPetMood.HAPPY ||
            cur.mood == StarPetMood.CELEBRATING ||
            cur.mood == StarPetMood.THINKING ||
            cur.mood == StarPetMood.ERROR
        if (isTransient) {
            val referenceTs = if (transientMoodSetAtMs > 0L) transientMoodSetAtMs else cur.lastInteractionMs
            if (referenceTs <= 0L || nowMs - referenceTs >= TRANSIENT_MOOD_TTL_MS) {
                val targetMood = when {
                    cur.hasPendingApproval -> StarPetMood.NEEDS_APPROVAL
                    cur.isFocusing(nowMs) -> StarPetMood.FOCUSING
                    cur.runningGoalsCount > 0 -> StarPetMood.WORKING
                    else -> restMood
                }
                val targetStatus = when (targetMood) {
                    StarPetMood.NEEDS_APPROVAL -> "待你确认：${cur.pendingApprovals.first().actionTitle}"
                    StarPetMood.FOCUSING -> "${cur.name}陪你心流专注中 · 剩余 ${cur.focusRemainingLabel(nowMs)}"
                    StarPetMood.WORKING -> "正在后台推进目标任务…"
                    else -> circadianGreeting(cur.name, nowTime)
                }
                _state.value = cur.copy(mood = targetMood, statusLine = targetStatus)
                return true
            }
            return false
        }
        if (!cur.isFocusing(nowMs) && !cur.hasPendingApproval && cur.runningGoalsCount == 0 &&
            (cur.mood == StarPetMood.IDLE || cur.mood == StarPetMood.SLEEPING) && cur.mood != restMood
        ) {
            _state.value = cur.copy(
                mood = restMood,
                statusLine = circadianGreeting(cur.name, nowTime),
            )
            return true
        }
        return false
    }

    fun setMood(mood: StarPetMood, customStatus: String? = null) {
        val nowMs = System.currentTimeMillis()
        rolloverDayAndEnergyIfNeeded(nowMs)
        val cur = _state.value
        val nextStatus = customStatus?.trim()?.take(48)?.ifEmpty { null } ?: mood.bubbleFor(cur.name)
        _state.value = cur.copy(
            mood = mood,
            statusLine = nextStatus,
            lastInteractionMs = nowMs,
        )
        if (mood == StarPetMood.HAPPY || mood == StarPetMood.CELEBRATING || mood == StarPetMood.ERROR) {
            scheduleTransientMoodReset(nowMs)
        } else {
            cancelTransientMoodReset()
        }
    }

    fun onWakeTriggered(followUpCommand: String) {
        val nowMs = System.currentTimeMillis()
        rolloverDayAndEnergyIfNeeded(nowMs)
        val cur = _state.value
        val msg = if (followUpCommand.isNotBlank()) {
            "收到，${cur.name}正在执行「${followUpCommand.take(14)}」"
        } else {
            "${cur.name}在呢，请说 ✦"
        }
        cancelTransientMoodReset()
        _state.value = cur.copy(
            mood = if (followUpCommand.isNotBlank()) StarPetMood.WORKING else StarPetMood.LISTENING,
            statusLine = msg,
            proactiveBubble = if (cur.permissions.allowProactiveNudges) msg else cur.proactiveBubble,
            proactiveBubbleAtMs = if (cur.permissions.allowProactiveNudges) nowMs else cur.proactiveBubbleAtMs,
            lastInteractionMs = nowMs,
        )
    }

    fun onTaskCompleted(success: Boolean, summary: String = "") {
        val nowMs = System.currentTimeMillis()
        rolloverDayAndEnergyIfNeeded(nowMs)
        val cur = _state.value
        val nextXp = cur.xp + if (success) 18 else 5
        val nextAffinity = (cur.affinity + if (success) 3 else 1).coerceAtMost(100)
        val nextTasks = cur.tasksCompletedToday + if (success) 1 else 0
        val nextMood = if (success) StarPetMood.CELEBRATING else StarPetMood.ERROR
        val nextStatus = summary.trim().take(42).ifBlank { nextMood.bubbleFor(cur.name) }
        saveCoreCounters(nextXp, nextAffinity, cur.energy, nextTasks, cur.petCountToday, nowMs)
        _state.value = cur.copy(
            mood = nextMood,
            statusLine = nextStatus,
            proactiveBubble = if (cur.permissions.allowProactiveNudges) nextStatus else cur.proactiveBubble,
            proactiveBubbleAtMs = if (cur.permissions.allowProactiveNudges) nowMs else cur.proactiveBubbleAtMs,
            xp = nextXp,
            affinity = nextAffinity,
            tasksCompletedToday = nextTasks,
            lastInteractionMs = nowMs,
        )
        scheduleTransientMoodReset(nowMs)
    }

    fun petHead(): String {
        val nowMs = System.currentTimeMillis()
        rolloverDayAndEnergyIfNeeded(nowMs)
        val cur = _state.value
        val nextXp = cur.xp + 6
        val nextAff = (cur.affinity + 4).coerceAtMost(100)
        val nextPets = cur.petCountToday + 1
        val replies = listOf(
            "${cur.name}轻晃光尾回应了你，默契值 +4 ✦",
            "收到你的鼓励，${cur.name}随时准备投入下一项任务",
            "状态满格！今天有什么想交给${cur.name}分担的？",
            "好舒服～${cur.name}的能量环正柔和亮起 ✦",
        )
        val line = replies[nextPets % replies.size]
        saveCoreCounters(nextXp, nextAff, cur.energy, cur.tasksCompletedToday, nextPets, nowMs)
        _state.value = cur.copy(
            mood = if (cur.hasPendingApproval) StarPetMood.NEEDS_APPROVAL else StarPetMood.HAPPY,
            statusLine = line,
            proactiveBubble = if (cur.permissions.allowProactiveNudges) line else cur.proactiveBubble,
            proactiveBubbleAtMs = if (cur.permissions.allowProactiveNudges) nowMs else cur.proactiveBubbleAtMs,
            xp = nextXp,
            affinity = nextAff,
            petCountToday = nextPets,
            lastInteractionMs = nowMs,
        )
        if (!cur.hasPendingApproval) {
            scheduleTransientMoodReset(nowMs)
        }
        return line
    }

    fun feedStardust(): String {
        val nowMs = System.currentTimeMillis()
        rolloverDayAndEnergyIfNeeded(nowMs)
        val cur = _state.value
        val nextEnergy = (cur.energy + 18).coerceAtMost(100)
        val nextXp = cur.xp + 12
        val nextAff = (cur.affinity + 5).coerceAtMost(100)
        val line = "${cur.name}吸收了星尘能量，活力值充能至 ${nextEnergy}% ✦"
        saveCoreCounters(nextXp, nextAff, nextEnergy, cur.tasksCompletedToday, cur.petCountToday, nowMs)
        _state.value = cur.copy(
            mood = if (cur.hasPendingApproval) StarPetMood.NEEDS_APPROVAL else StarPetMood.HAPPY,
            statusLine = line,
            xp = nextXp,
            affinity = nextAff,
            energy = nextEnergy,
            lastInteractionMs = nowMs,
        )
        if (!cur.hasPendingApproval) {
            scheduleTransientMoodReset(nowMs)
        }
        return line
    }

    /** Logs +1 cup of water toward the 8-cup daily goal, awarding XP, affinity, and energy. */
    fun drinkWater(): String {
        val nowMs = System.currentTimeMillis()
        rolloverDayAndEnergyIfNeeded(nowMs)
        val cur = _state.value
        val nextCups = cur.waterCupsToday + 1
        val goalJustReached = cur.waterCupsToday < StarPetState.WATER_GOAL_CUPS && nextCups >= StarPetState.WATER_GOAL_CUPS
        val nextXp = cur.xp + if (goalJustReached) 25 else 10
        val nextAff = (cur.affinity + if (goalJustReached) 6 else 3).coerceAtMost(100)
        val nextEnergy = (cur.energy + 10).coerceAtMost(100)
        val line = when {
            goalJustReached -> "今日喝水 ${nextCups}/${StarPetState.WATER_GOAL_CUPS} 杯达标，${cur.name}为你庆祝 ✦"
            nextCups > StarPetState.WATER_GOAL_CUPS -> "第 $nextCups 杯水记录完成，水分充足 ✦"
            nextCups % 2 == 1 -> "今日第 ${nextCups}/${StarPetState.WATER_GOAL_CUPS} 杯水打卡完成，继续保持 ✦"
            else -> "补水进度 ${nextCups}/${StarPetState.WATER_GOAL_CUPS}，活力值 ${nextEnergy}% ✦"
        }
        prefs.edit()
            .putInt(K_WATER_CUPS, nextCups)
            .putInt(K_XP, nextXp)
            .putInt(K_AFFINITY, nextAff)
            .putInt(K_ENERGY, nextEnergy)
            .putLong(K_LAST_ENERGY_TS, nowMs)
            .apply()
        _state.value = cur.copy(
            mood = if (goalJustReached) StarPetMood.CELEBRATING else StarPetMood.HAPPY,
            statusLine = line,
            proactiveBubble = if (cur.permissions.allowProactiveNudges) line else cur.proactiveBubble,
            proactiveBubbleAtMs = if (cur.permissions.allowProactiveNudges) nowMs else cur.proactiveBubbleAtMs,
            xp = nextXp,
            affinity = nextAff,
            energy = nextEnergy,
            waterCupsToday = nextCups,
            lastInteractionMs = nowMs,
        )
        scheduleTransientMoodReset(nowMs)
        return line
    }

    /** Enters serene Focus Session (`FOCUSING` mood with live countdown). */
    fun startFocus(minutes: Int = 25): String {
        val nowMs = System.currentTimeMillis()
        rolloverDayAndEnergyIfNeeded(nowMs)
        val cur = _state.value
        val mins = minutes.coerceIn(1, 180)
        val endsAt = nowMs + mins * 60_000L
        val line = "${cur.name}已进入 ${mins} 分钟心流专注守护 ✦"
        prefs.edit()
            .putLong(K_FOCUS_ENDS_AT, endsAt)
            .putInt(K_FOCUS_DURATION_MIN, mins)
            .apply()
        cancelTransientMoodReset()
        _state.value = cur.copy(
            mood = StarPetMood.FOCUSING,
            statusLine = line,
            proactiveBubble = if (cur.permissions.allowProactiveNudges) "专注守护中 · ${mins} 分钟" else cur.proactiveBubble,
            proactiveBubbleAtMs = if (cur.permissions.allowProactiveNudges) nowMs else cur.proactiveBubbleAtMs,
            focusEndsAtMs = endsAt,
            focusDurationMin = mins,
            lastInteractionMs = nowMs,
        )
        scheduleFocusCompletion(mins * 60_000L)
        return line
    }

    /** Ends active Focus session; celebrates and awards bonus XP when completed. */
    fun stopFocus(completed: Boolean = false): String {
        val nowMs = System.currentTimeMillis()
        rolloverDayAndEnergyIfNeeded(nowMs)
        cancelFocusCompletion()
        val cur = _state.value
        if (!completed && cur.focusEndsAtMs <= 0L) {
            return "${cur.name}当前未处于专注时段，随时可开启 25 分钟专注 ✦"
        }
        val earnedMin = if (completed) {
            cur.focusDurationMin.coerceAtLeast(1)
        } else {
            val totalMs = cur.focusDurationMin.coerceAtLeast(1) * 60_000L
            val startedAt = cur.focusEndsAtMs - totalMs
            ((nowMs - startedAt) / 60_000L).toInt().coerceIn(0, cur.focusDurationMin)
        }
        val nextFocusToday = cur.focusMinutesToday + earnedMin
        val nextXp = cur.xp + if (completed) (15 + earnedMin) else (earnedMin / 2).coerceAtLeast(2)
        val nextAff = (cur.affinity + if (completed) 5 else 1).coerceAtMost(100)
        val nextTasks = cur.tasksCompletedToday + if (completed) 1 else 0
        val line = when {
            completed -> "专注 ${earnedMin} 分钟达成！今日累计 ${nextFocusToday} 分钟 ✦"
            earnedMin > 0 -> "专注已收尾，本次记入 ${earnedMin} 分钟，起身放松一下吧"
            else -> "专注已提前结束，调整好节奏后随时再启程"
        }
        prefs.edit()
            .putInt(K_FOCUS_MINUTES, nextFocusToday)
            .putLong(K_FOCUS_ENDS_AT, 0L)
            .putInt(K_XP, nextXp)
            .putInt(K_AFFINITY, nextAff)
            .putInt(K_TASKS, nextTasks)
            .apply()
        val nextMood = when {
            cur.hasPendingApproval -> StarPetMood.NEEDS_APPROVAL
            completed -> StarPetMood.CELEBRATING
            cur.runningGoalsCount > 0 -> StarPetMood.WORKING
            else -> restingMood()
        }
        _state.value = cur.copy(
            mood = nextMood,
            statusLine = line,
            proactiveBubble = if (cur.permissions.allowProactiveNudges) line else cur.proactiveBubble,
            proactiveBubbleAtMs = if (cur.permissions.allowProactiveNudges) nowMs else cur.proactiveBubbleAtMs,
            xp = nextXp,
            affinity = nextAff,
            tasksCompletedToday = nextTasks,
            focusMinutesToday = nextFocusToday,
            focusEndsAtMs = 0L,
            lastInteractionMs = nowMs,
        )
        if (nextMood == StarPetMood.CELEBRATING) {
            scheduleTransientMoodReset(nowMs)
        }
        return line
    }

    /** Records today's emotional state into the Mood Diary and replies warmly. */
    fun logDailyMood(label: String): String {
        val nowMs = System.currentTimeMillis()
        rolloverDayAndEnergyIfNeeded(nowMs)
        val cur = _state.value
        val normalized = normalizeMoodLabel(label)
        val stamp = LocalDateTime.now().format(DIARY_TIME_FMT)
        val entry = "$stamp · $normalized"
        val nextDiary = (listOf(entry) + cur.moodDiary).take(MAX_DIARY_ENTRIES)
        val nextXp = cur.xp + 8
        val nextAff = (cur.affinity + 4).coerceAtMost(100)
        val nextEnergy = (cur.energy + if (normalized == "有点小累") 8 else 4).coerceAtMost(100)
        val line = when (normalized) {
            "元气满满" -> "已记下今日元气状态，${cur.name}陪你乘风推进 ✦"
            "平静专注" -> "平静专注是最稳的节奏，${cur.name}安静伴你左右 ✦"
            "有点小累" -> "辛苦了，放慢一点节奏，繁琐事务交给${cur.name}分担 ✦"
            "灵感爆发" -> "灵感很珍贵，快记成目标让${cur.name}帮你推进落地 ✦"
            else -> "已记录今日心情「$normalized」，${cur.name}一直在 ✦"
        }
        prefs.edit()
            .putString(K_TODAY_MOOD, normalized)
            .putString(K_MOOD_DIARY, nextDiary.joinToString("\n"))
            .putInt(K_XP, nextXp)
            .putInt(K_AFFINITY, nextAff)
            .putInt(K_ENERGY, nextEnergy)
            .putLong(K_LAST_ENERGY_TS, nowMs)
            .apply()
        _state.value = cur.copy(
            mood = if (cur.hasPendingApproval) StarPetMood.NEEDS_APPROVAL else StarPetMood.HAPPY,
            statusLine = line,
            xp = nextXp,
            affinity = nextAff,
            energy = nextEnergy,
            todayMoodLabel = normalized,
            moodDiary = nextDiary,
            lastInteractionMs = nowMs,
        )
        if (!cur.hasPendingApproval) {
            scheduleTransientMoodReset(nowMs)
        }
        return line
    }

    fun setSkin(skin: StarPetSkin) {
        val nowMs = System.currentTimeMillis()
        rolloverDayAndEnergyIfNeeded(nowMs)
        val cur = _state.value
        // If user hasn't customized name away from a built-in mascot default name, sync name naturally!
        val isBuiltInDefaultName = cur.name == StarPetState.DEFAULT_NAME ||
            cur.name == "赤鸢 · 翎" ||
            StarPetSkin.entries.any { it.labelZh == cur.name }
        val nextName = if (isBuiltInDefaultName) skin.labelZh else cur.name
        prefs.edit()
            .putString(K_SKIN, skin.id)
            .putString(K_NAME, nextName)
            .apply()
        val bubble = "已切换为「${skin.labelZh}」✦"
        _state.value = cur.copy(
            name = nextName,
            skin = skin,
            mood = if (cur.hasPendingApproval) StarPetMood.NEEDS_APPROVAL else StarPetMood.HAPPY,
            statusLine = bubble,
            proactiveBubble = if (cur.permissions.allowProactiveNudges) bubble else cur.proactiveBubble,
            proactiveBubbleAtMs = if (cur.permissions.allowProactiveNudges) nowMs else cur.proactiveBubbleAtMs,
            lastInteractionMs = nowMs,
        )
        if (!cur.hasPendingApproval) {
            scheduleTransientMoodReset(nowMs)
        }
    }

    fun setAccessory(accessory: StarPetAccessory) {
        val nowMs = System.currentTimeMillis()
        rolloverDayAndEnergyIfNeeded(nowMs)
        val cur = _state.value
        prefs.edit().putString(K_ACCESSORY, accessory.id).apply()
        val line = if (accessory == StarPetAccessory.NONE) {
            "已切换为原初极简形态 ✦"
        } else {
            "${cur.name}已佩戴「${accessory.labelZh}」✦"
        }
        _state.value = cur.copy(
            accessory = accessory,
            mood = if (cur.hasPendingApproval) StarPetMood.NEEDS_APPROVAL else StarPetMood.HAPPY,
            statusLine = line,
            lastInteractionMs = nowMs,
        )
        if (!cur.hasPendingApproval) {
            scheduleTransientMoodReset(nowMs)
        }
    }

    fun rename(newName: String) {
        val nowMs = System.currentTimeMillis()
        val clean = newName.trim().take(12).ifBlank { _state.value.skin.labelZh }
        prefs.edit().putString(K_NAME, clean).apply()
        _state.value = _state.value.copy(
            name = clean,
            mood = if (_state.value.hasPendingApproval) StarPetMood.NEEDS_APPROVAL else StarPetMood.HAPPY,
            statusLine = "以后我就叫「$clean」✦",
            lastInteractionMs = nowMs,
        )
        if (!_state.value.hasPendingApproval) {
            scheduleTransientMoodReset(nowMs)
        }
    }

    fun setFloatingPetEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(K_FLOATING, enabled).apply()
        _state.value = _state.value.copy(floatingPetEnabled = enabled)
    }

    /** Executes a zero-token in-chat/voice pet command and returns the spoken reply, or null if unrelated. */
    fun tryHandleCommand(rawText: String): String? {
        val petName = _state.value.name
        val cmd = SolStarPetCommandParser.parse(rawText, currentPetName = petName) ?: return null
        return when (cmd) {
            SolStarPetCommandParser.PetCommand.PetHead -> petHead()
            SolStarPetCommandParser.PetCommand.FeedStardust -> feedStardust()
            SolStarPetCommandParser.PetCommand.DrinkWater -> drinkWater()
            is SolStarPetCommandParser.PetCommand.StartFocus -> startFocus(cmd.minutes)
            SolStarPetCommandParser.PetCommand.StopFocus -> stopFocus(completed = false)
            is SolStarPetCommandParser.PetCommand.LogMood -> logDailyMood(cmd.label)
            is SolStarPetCommandParser.PetCommand.ChangeSkin -> {
                setSkin(cmd.skin)
                "已切换伴侣形象为「${cmd.skin.labelZh}」✦"
            }
            is SolStarPetCommandParser.PetCommand.ChangeAccessory -> {
                setAccessory(cmd.accessory)
                if (cmd.accessory == StarPetAccessory.NONE) {
                    "已恢复${_state.value.name}的原初形态 ✦"
                } else {
                    "已为${_state.value.name}佩戴「${cmd.accessory.labelZh}」✦"
                }
            }
            is SolStarPetCommandParser.PetCommand.Rename -> {
                rename(cmd.newName)
                "好的，以后我就叫「${cmd.newName}」✦"
            }
            is SolStarPetCommandParser.PetCommand.SetFloating -> {
                setFloatingPetEnabled(cmd.enabled)
                val name = _state.value.name
                if (cmd.enabled) "桌面悬浮伴侣「$name」已开启 ✦" else "桌面悬浮伴侣「$name」已收起，随时可再唤出。"
            }
        }
    }

    // =========================================================================
    // Internal helpers & Persistence
    // =========================================================================

    private fun inferCategory(title: String): PetGoalCategory = when {
        title.contains("喝水") || title.contains("护眼") || title.contains("运动") || title.contains("睡眠") -> PetGoalCategory.LIFE
        title.contains("学习") || title.contains("复习") || title.contains("论文") || title.contains("背单词") -> PetGoalCategory.STUDY
        title.contains("监控") || title.contains("盯梢") || title.contains("预警") || title.contains("价格") -> PetGoalCategory.MONITOR
        else -> PetGoalCategory.WORK
    }

    private fun defaultStepsFor(title: String, category: PetGoalCategory): List<String> = when (category) {
        PetGoalCategory.WORK -> listOf("收集「${title.take(12)}」所需素材", "生成结构化方案或摘要", "核对并归档成果")
        PetGoalCategory.LIFE -> listOf("设定温和提醒节奏", "记录今日完成情况")
        PetGoalCategory.STUDY -> listOf("梳理核心要点清单", "完成本轮练习与复盘")
        PetGoalCategory.MONITOR -> listOf("持续静默巡检关键变动", "触发阈值时推送精简摘要")
    }

    private fun normalizeMoodLabel(raw: String): String {
        val clean = raw.trim().take(12)
        return when {
            clean.isBlank() -> "平静专注"
            clean == "元气" -> "元气满满"
            clean == "平静" -> "平静专注"
            clean == "小累" || clean == "有点累" -> "有点小累"
            clean == "灵感" -> "灵感爆发"
            else -> clean
        }
    }

    private fun appendMessageList(
        existing: List<PetQuickMessage>,
        next: PetQuickMessage,
    ): List<PetQuickMessage> = (existing + next).takeLast(MAX_QUICK_MESSAGES)

    private fun newId(prefix: String): String = "${prefix}_${UUID.randomUUID().toString().take(8)}"

    private fun scheduleTransientMoodReset(nowMs: Long) {
        transientMoodSetAtMs = nowMs
        mainHandler?.removeCallbacks(transientResetRunnable)
        mainHandler?.postDelayed(transientResetRunnable, TRANSIENT_MOOD_TTL_MS + 60L)
    }

    private fun cancelTransientMoodReset() {
        transientMoodSetAtMs = 0L
        mainHandler?.removeCallbacks(transientResetRunnable)
    }

    private fun scheduleFocusCompletion(delayMs: Long) {
        mainHandler?.removeCallbacks(focusCompleteRunnable)
        mainHandler?.postDelayed(focusCompleteRunnable, (delayMs + 60L).coerceAtLeast(250L))
    }

    private fun cancelFocusCompletion() {
        mainHandler?.removeCallbacks(focusCompleteRunnable)
    }

    private fun persistGoals(goals: List<PetGoal>) {
        val encoded = runCatching { json.encodeToString(goals) }.getOrNull() ?: return
        prefs.edit()
            .putBoolean(K_GOALS_INIT, true)
            .putString(K_GOALS_JSON, encoded)
            .apply()
    }

    private fun persistApprovals(items: List<PetApprovalItem>) {
        val encoded = runCatching { json.encodeToString(items) }.getOrNull() ?: return
        prefs.edit().putString(K_APPROVALS_JSON, encoded).apply()
    }

    private fun persistPermissions(permissions: PetPermissions) {
        val encoded = runCatching { json.encodeToString(permissions) }.getOrNull() ?: return
        prefs.edit().putString(K_PERMISSIONS_JSON, encoded).apply()
    }

    private fun persistQuickMessages(messages: List<PetQuickMessage>) {
        val encoded = runCatching { json.encodeToString(messages) }.getOrNull() ?: return
        prefs.edit().putString(K_QUICK_MESSAGES_JSON, encoded).apply()
    }

    private fun saveCoreCounters(
        xp: Int,
        affinity: Int,
        energy: Int,
        tasks: Int,
        pets: Int,
        nowMs: Long,
    ) {
        prefs.edit()
            .putInt(K_XP, xp)
            .putInt(K_AFFINITY, affinity)
            .putInt(K_ENERGY, energy)
            .putInt(K_TASKS, tasks)
            .putInt(K_PETS, pets)
            .putLong(K_LAST_ENERGY_TS, nowMs)
            .apply()
    }

    private fun rolloverDayAndEnergyIfNeeded(nowMs: Long) {
        val cur = _state.value
        val today = LocalDate.now()
        val todayKey = today.format(DAY_KEY_FMT)

        var updated = cur
        var editor: SharedPreferences.Editor? = null
        fun edit(): SharedPreferences.Editor = editor ?: prefs.edit().also { editor = it }

        // 1. Midnight day rollover + consecutive streak tracking
        if (cur.dayKey != todayKey) {
            val nextStreak = if (cur.dayKey.isBlank()) {
                cur.streakDays.coerceAtLeast(1)
            } else {
                val prevDate = runCatching { LocalDate.parse(cur.dayKey, DAY_KEY_FMT) }.getOrNull()
                val diff = if (prevDate != null) ChronoUnit.DAYS.between(prevDate, today) else 0L
                when {
                    diff == 1L -> (cur.streakDays + 1).coerceAtLeast(1)
                    diff > 1L -> 1
                    else -> cur.streakDays.coerceAtLeast(1)
                }
            }
            val nowTime = LocalTime.now()
            val shouldRefreshStatus = !cur.isFocusing(nowMs) && !cur.hasPendingApproval && cur.runningGoalsCount == 0
            updated = updated.copy(
                dayKey = todayKey,
                streakDays = nextStreak,
                tasksCompletedToday = 0,
                petCountToday = 0,
                waterCupsToday = 0,
                focusMinutesToday = 0,
                todayMoodLabel = "",
                mood = if (shouldRefreshStatus) restingMood(nowTime) else updated.mood,
                statusLine = if (shouldRefreshStatus) circadianGreeting(updated.name, nowTime) else updated.statusLine,
            )
            edit()
                .putString(K_DAY_KEY, todayKey)
                .putInt(K_STREAK_DAYS, nextStreak)
                .putInt(K_TASKS, 0)
                .putInt(K_PETS, 0)
                .putInt(K_WATER_CUPS, 0)
                .putInt(K_FOCUS_MINUTES, 0)
                .putString(K_TODAY_MOOD, "")
        }

        // 2. Natural energy decay over elapsed hours
        val lastEnergyTs = prefs.getLong(K_LAST_ENERGY_TS, 0L)
        if (lastEnergyTs <= 0L) {
            edit().putLong(K_LAST_ENERGY_TS, nowMs)
        } else if (nowMs > lastEnergyTs) {
            val elapsedHours = ((nowMs - lastEnergyTs) / 3_600_000L).toInt()
            if (elapsedHours >= 1) {
                val decayed = (updated.energy - elapsedHours * ENERGY_DECAY_PER_HOUR)
                    .coerceIn(ENERGY_DECAY_FLOOR, 100)
                val advancedTs = lastEnergyTs + elapsedHours * 3_600_000L
                updated = updated.copy(energy = decayed)
                edit()
                    .putInt(K_ENERGY, decayed)
                    .putLong(K_LAST_ENERGY_TS, advancedTs)
            }
        }

        editor?.apply()
        if (updated !== cur) {
            _state.value = updated
        }
    }

    private fun seedInitialGoals(nowMs: Long): List<PetGoal> = listOf(
        PetGoal(
            id = "goal_seed_brief",
            title = "每日早报整理",
            category = PetGoalCategory.WORK,
            steps = listOf(
                PetGoalStep("seed_b_1", "汇总今日核心日程与待办", done = true),
                PetGoalStep("seed_b_2", "提炼关键行业与团队动态", done = false),
                PetGoalStep("seed_b_3", "生成 3 分钟精简晨间卡片", done = false),
            ),
            status = PetGoalStatus.ACTIVE,
            progress = 1f / 3f,
            linkedSchedule = "每天 08:30",
            lastUpdateNote = "已完成 1/3 · 可随时触发自主整理",
            requiresExternalAction = false,
            createdAtMs = nowMs,
            updatedAtMs = nowMs,
        ),
        PetGoal(
            id = "goal_seed_health",
            title = "护眼与喝水提醒",
            category = PetGoalCategory.LIFE,
            steps = listOf(
                PetGoalStep("seed_h_1", "每 50 分钟温和提醒远眺护眼", done = false),
                PetGoalStep("seed_h_2", "今日补水 8 杯节奏追踪", done = false),
            ),
            status = PetGoalStatus.ACTIVE,
            progress = 0f,
            linkedSchedule = "工作时段守护",
            lastUpdateNote = "静默守护中 · 不打断专注心流",
            requiresExternalAction = false,
            createdAtMs = nowMs,
            updatedAtMs = nowMs,
        ),
    )

    private fun load(): StarPetState {
        val nowMs = System.currentTimeMillis()
        val today = LocalDate.now()
        val todayKey = today.format(DAY_KEY_FMT)
        val savedDayKey = prefs.getString(K_DAY_KEY, "").orEmpty()

        val savedNameRaw = prefs.getString(K_NAME, null)?.trim().orEmpty()
        val skin = StarPetSkin.fromId(prefs.getString(K_SKIN, StarPetSkin.SPIRIT_FOX.id))
        val name = savedNameRaw.ifBlank { StarPetState.DEFAULT_NAME }
        val accessory = StarPetAccessory.fromId(prefs.getString(K_ACCESSORY, StarPetAccessory.NONE.id))
        val xp = prefs.getInt(K_XP, 20).coerceAtLeast(0)
        val affinity = prefs.getInt(K_AFFINITY, 72).coerceIn(0, 100)
        var energy = prefs.getInt(K_ENERGY, 94).coerceIn(10, 100)
        val floatingPetEnabled = prefs.getBoolean(K_FLOATING, true)
        val focusEndsAtMs = prefs.getLong(K_FOCUS_ENDS_AT, 0L).coerceAtLeast(0L)
        val focusDurationMin = prefs.getInt(K_FOCUS_DURATION_MIN, 25).coerceIn(1, 180)
        val diaryRaw = prefs.getString(K_MOOD_DIARY, "").orEmpty()
        val moodDiary = diaryRaw.split('\n').map { it.trim() }.filter { it.isNotEmpty() }.take(MAX_DIARY_ENTRIES)

        val editor = prefs.edit()
        var dirty = false

        // Load or seed Muse Goals
        val goalsInit = prefs.getBoolean(K_GOALS_INIT, false)
        val goalsRaw = prefs.getString(K_GOALS_JSON, null)
        val goals: List<PetGoal> = when {
            goalsRaw != null -> runCatching { json.decodeFromString<List<PetGoal>>(goalsRaw) }.getOrElse { emptyList() }
            !goalsInit -> {
                val seeded = seedInitialGoals(nowMs)
                runCatching { json.encodeToString(seeded) }.getOrNull()?.let { encoded ->
                    editor.putBoolean(K_GOALS_INIT, true).putString(K_GOALS_JSON, encoded)
                    dirty = true
                }
                seeded
            }
            else -> emptyList()
        }

        // Load pending Human-in-the-Loop approvals
        val approvalsRaw = prefs.getString(K_APPROVALS_JSON, null)
        val pendingApprovals: List<PetApprovalItem> = if (approvalsRaw != null) {
            runCatching { json.decodeFromString<List<PetApprovalItem>>(approvalsRaw) }.getOrElse { emptyList() }
        } else {
            emptyList()
        }

        // Load Granular Privacy & Autonomy Permissions
        val permsRaw = prefs.getString(K_PERMISSIONS_JSON, null)
        val permissions: PetPermissions = if (permsRaw != null) {
            runCatching { json.decodeFromString<PetPermissions>(permsRaw) }.getOrElse { PetPermissions() }
        } else {
            PetPermissions()
        }

        // Load Quick Companion Messages
        val msgsRaw = prefs.getString(K_QUICK_MESSAGES_JSON, null)
        val quickMessages: List<PetQuickMessage> = if (msgsRaw != null) {
            runCatching { json.decodeFromString<List<PetQuickMessage>>(msgsRaw) }.getOrElse { emptyList() }
        } else {
            emptyList()
        }

        var streakDays = prefs.getInt(K_STREAK_DAYS, 1).coerceAtLeast(1)
        var tasksToday = prefs.getInt(K_TASKS, 0).coerceAtLeast(0)
        var petsToday = prefs.getInt(K_PETS, 0).coerceAtLeast(0)
        var waterToday = prefs.getInt(K_WATER_CUPS, 0).coerceAtLeast(0)
        var focusMinutesToday = prefs.getInt(K_FOCUS_MINUTES, 0).coerceAtLeast(0)
        var todayMood = prefs.getString(K_TODAY_MOOD, "").orEmpty()

        // Midnight day rollover on load
        if (savedDayKey != todayKey) {
            if (savedDayKey.isNotBlank()) {
                val prevDate = runCatching { LocalDate.parse(savedDayKey, DAY_KEY_FMT) }.getOrNull()
                val diff = if (prevDate != null) ChronoUnit.DAYS.between(prevDate, today) else 0L
                streakDays = when {
                    diff == 1L -> (streakDays + 1).coerceAtLeast(1)
                    diff > 1L -> 1
                    else -> streakDays
                }
                tasksToday = 0
                petsToday = 0
                waterToday = 0
                focusMinutesToday = 0
                todayMood = ""
            }
            editor
                .putString(K_DAY_KEY, todayKey)
                .putInt(K_STREAK_DAYS, streakDays)
                .putInt(K_TASKS, tasksToday)
                .putInt(K_PETS, petsToday)
                .putInt(K_WATER_CUPS, waterToday)
                .putInt(K_FOCUS_MINUTES, focusMinutesToday)
                .putString(K_TODAY_MOOD, todayMood)
            dirty = true
        }

        // Natural energy decay on load
        val lastEnergyTs = prefs.getLong(K_LAST_ENERGY_TS, 0L)
        if (lastEnergyTs <= 0L) {
            editor.putLong(K_LAST_ENERGY_TS, nowMs)
            dirty = true
        } else if (nowMs > lastEnergyTs) {
            val elapsedHours = ((nowMs - lastEnergyTs) / 3_600_000L).toInt()
            if (elapsedHours >= 1) {
                energy = (energy - elapsedHours * ENERGY_DECAY_PER_HOUR).coerceIn(ENERGY_DECAY_FLOOR, 100)
                editor
                    .putInt(K_ENERGY, energy)
                    .putLong(K_LAST_ENERGY_TS, lastEnergyTs + elapsedHours * 3_600_000L)
                dirty = true
            }
        }
        if (dirty) editor.apply()

        val nowTime = LocalTime.now()
        val activeFocus = focusEndsAtMs > nowMs
        val hasRunningGoal = goals.any { it.status == PetGoalStatus.RUNNING }
        val initialMood = when {
            pendingApprovals.isNotEmpty() -> StarPetMood.NEEDS_APPROVAL
            activeFocus -> StarPetMood.FOCUSING
            hasRunningGoal -> StarPetMood.WORKING
            else -> restingMood(nowTime)
        }
        val initialStatus = when (initialMood) {
            StarPetMood.NEEDS_APPROVAL -> "待你确认：${pendingApprovals.first().actionTitle}"
            StarPetMood.FOCUSING -> "${name}正在陪你心流专注中 ✦"
            StarPetMood.WORKING -> "正在后台推进目标任务…"
            else -> circadianGreeting(name, nowTime)
        }

        return StarPetState(
            name = name,
            skin = skin,
            accessory = accessory,
            mood = initialMood,
            statusLine = initialStatus,
            xp = xp,
            affinity = affinity,
            energy = energy,
            tasksCompletedToday = tasksToday,
            petCountToday = petsToday,
            floatingPetEnabled = floatingPetEnabled,
            lastInteractionMs = 0L,
            waterCupsToday = waterToday,
            focusMinutesToday = focusMinutesToday,
            focusEndsAtMs = focusEndsAtMs,
            focusDurationMin = focusDurationMin,
            todayMoodLabel = todayMood,
            moodDiary = moodDiary,
            streakDays = streakDays,
            dayKey = todayKey,
            goals = goals,
            pendingApprovals = pendingApprovals,
            permissions = permissions,
            voiceAmplitude = 0f,
            quickMessages = quickMessages,
            proactiveBubble = "",
            proactiveBubbleAtMs = 0L,
        )
    }

    companion object {
        val GOAL_PRESETS: List<PetGoalPreset> = listOf(
            PetGoalPreset(
                id = "daily_brief",
                title = "每日早报整理",
                category = PetGoalCategory.WORK,
                linkedSchedule = "每天 08:30",
                steps = listOf("汇聚今日日程与待办重点", "整理关注领域最新资讯", "生成 3 分钟精简晨报"),
                requiresExternalAction = false,
            ),
            PetGoalPreset(
                id = "calendar_watch",
                title = "重要日程盯梢",
                category = PetGoalCategory.MONITOR,
                linkedSchedule = "提前 15 分钟提醒",
                steps = listOf("扫描高优先级会议与截止点", "提前准备会议议程与资料", "临近前静默提醒确认"),
                requiresExternalAction = true,
            ),
            PetGoalPreset(
                id = "meeting_archive",
                title = "会议纪要自动归档",
                category = PetGoalCategory.WORK,
                linkedSchedule = "会后自动触发",
                steps = listOf("提炼结论与负责人清单", "关联对应项目目标", "同步归档至知识库"),
                requiresExternalAction = true,
            ),
            PetGoalPreset(
                id = "health_nudge",
                title = "护眼与喝水提醒",
                category = PetGoalCategory.LIFE,
                linkedSchedule = "每 50 分钟",
                steps = listOf("提醒 20 秒远眺放松眼肌", "记录今日补水 8 杯进度"),
                requiresExternalAction = false,
            ),
        )

        private const val PREFS = "sol_next_star_pet_v1"
        private const val K_NAME = "pet_name"
        private const val K_SKIN = "pet_skin"
        private const val K_ACCESSORY = "pet_accessory"
        private const val K_XP = "pet_xp"
        private const val K_AFFINITY = "pet_affinity"
        private const val K_ENERGY = "pet_energy"
        private const val K_TASKS = "pet_tasks"
        private const val K_PETS = "pet_pets"
        private const val K_FLOATING = "pet_floating"
        private const val K_DAY_KEY = "pet_day_key"
        private const val K_STREAK_DAYS = "pet_streak_days"
        private const val K_WATER_CUPS = "pet_water_cups"
        private const val K_FOCUS_MINUTES = "pet_focus_minutes"
        private const val K_FOCUS_ENDS_AT = "pet_focus_ends_at"
        private const val K_FOCUS_DURATION_MIN = "pet_focus_duration_min"
        private const val K_TODAY_MOOD = "pet_today_mood"
        private const val K_MOOD_DIARY = "pet_mood_diary"
        private const val K_LAST_ENERGY_TS = "pet_last_energy_ts"

        private const val K_GOALS_INIT = "muse_goals_initialized_v1"
        private const val K_GOALS_JSON = "muse_goals_json_v1"
        private const val K_APPROVALS_JSON = "muse_approvals_json_v1"
        private const val K_PERMISSIONS_JSON = "muse_permissions_json_v1"
        private const val K_QUICK_MESSAGES_JSON = "muse_quick_messages_json_v1"

        private const val TRANSIENT_MOOD_TTL_MS = 8_000L
        private const val ENERGY_DECAY_PER_HOUR = 3
        private const val ENERGY_DECAY_FLOOR = 25
        private const val MAX_DIARY_ENTRIES = 20
        private const val MAX_GOALS = 24
        private const val MAX_APPROVALS = 12
        private const val MAX_QUICK_MESSAGES = 30

        private val DAY_KEY_FMT: DateTimeFormatter = DateTimeFormatter.ISO_LOCAL_DATE
        private val DIARY_TIME_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("MM-dd HH:mm", Locale.ROOT)
    }
}
