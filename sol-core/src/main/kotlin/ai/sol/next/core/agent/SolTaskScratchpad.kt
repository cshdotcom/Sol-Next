/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.core.agent

import ai.sol.next.core.graph.SolTaskRun
import java.io.File
import java.util.Locale
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * **Persisted 40+ Step Cross-App Working Memory Scratchpad (`SolTaskScratchpad`)**
 *
 * Pinned into EVERY multimodal prompt window (both `<= 26` and `> 26` messages) and persisted
 * atomically to disk so multi-app research, price comparison, copy-paste, form filling, and
 * 8-pass auto-recovery restarts NEVER lose extracted facts, visited apps, completed subgoals,
 * or seen blockers.
 */
class SolTaskScratchpad(
    val goal: String,
    private val checkpointFile: File? = null,
) {
    @Serializable
    data class ExtractedFact(
        val app: String,
        val key: String,
        val value: String,
        val step: Int,
    )

    @Serializable
    data class ScratchpadSnapshot(
        val goal: String,
        val stepCount: Int,
        val completedSubgoals: List<String>,
        val extractedFacts: List<ExtractedFact>,
        val visitedApps: List<String>,
        val blockersSeen: List<String>,
        val pendingSteps: List<String>,
        val updatedAtMs: Long,
    )

    private val lock = Any()
    private val _completedSubgoals = LinkedHashSet<String>()
    private val _extractedFacts = LinkedHashMap<String, ExtractedFact>()
    private val _visitedApps = LinkedHashSet<String>()
    private val _blockersSeen = LinkedHashSet<String>()
    private val _pendingSteps = mutableListOf<String>()
    private var stepCount: Int = 0

    init {
        loadCheckpoint()
    }

    val completedSubgoals: List<String> get() = synchronized(lock) { _completedSubgoals.toList() }
    val extractedFacts: Map<String, ExtractedFact> get() = synchronized(lock) { LinkedHashMap(_extractedFacts) }
    val visitedApps: List<String> get() = synchronized(lock) { _visitedApps.toList() }
    val blockersSeen: List<String> get() = synchronized(lock) { _blockersSeen.toList() }
    val pendingSteps: List<String> get() = synchronized(lock) { _pendingSteps.toList() }
    val totalSteps: Int get() = synchronized(lock) { stepCount }

    fun seedPendingSubgoals(clauses: List<String>) {
        if (clauses.isEmpty()) return
        synchronized(lock) {
            if (_pendingSteps.isEmpty() && _completedSubgoals.isEmpty()) {
                clauses.take(12).forEach { c ->
                    val clean = c.trim().take(64)
                    if (clean.isNotEmpty() && clean !in _pendingSteps) _pendingSteps += clean
                }
            }
        }
    }

    fun recordAppVisit(appOrPkg: String) {
        val clean = appOrPkg.trim()
        if (clean.isBlank() || clean == "ai.sol.next") return
        synchronized(lock) {
            val friendly = ai.sol.next.core.hyper.SolAppPlaybookAtlas.resolveAppName(clean)
                ?.takeIf { it.isNotBlank() } ?: clean.substringAfterLast('.')
            if (_visitedApps.add(friendly) && _visitedApps.size > 20) {
                val first = _visitedApps.firstOrNull()
                if (first != null) _visitedApps.remove(first)
            }
        }
    }

    fun recordFact(app: String, key: String, value: String, step: Int = stepCount) {
        val cleanKey = key.trim().take(48)
        val cleanVal = value.trim().replace("\n", "; ").take(320)
        if (cleanKey.isEmpty() || cleanVal.isEmpty()) return
        synchronized(lock) {
            val cleanApp = app.trim().ifBlank { "当前" }.take(24)
            _extractedFacts[cleanKey] = ExtractedFact(cleanApp, cleanKey, cleanVal, step)
            while (_extractedFacts.size > 40) {
                val oldest = _extractedFacts.keys.firstOrNull() ?: break
                _extractedFacts.remove(oldest)
            }
            saveCheckpointLocked()
        }
    }

    fun markSubgoalCompleted(subgoal: String) {
        val clean = subgoal.trim().take(64)
        if (clean.isEmpty()) return
        synchronized(lock) {
            _completedSubgoals += clean
            _pendingSteps.removeAll { it.equals(clean, ignoreCase = true) || clean.contains(it) || it.contains(clean) }
            saveCheckpointLocked()
        }
    }

    fun recordBlocker(blocker: String) {
        val clean = blocker.trim().take(72)
        if (clean.isEmpty()) return
        synchronized(lock) {
            _blockersSeen += clean
            while (_blockersSeen.size > 10) {
                val oldest = _blockersSeen.firstOrNull() ?: break
                _blockersSeen.remove(oldest)
            }
            saveCheckpointLocked()
        }
    }

    fun observeToolStep(
        step: Int,
        toolName: String,
        appPkg: String,
        succeeded: Boolean,
        newlyCompletedSubgoals: List<String> = emptyList(),
    ) {
        synchronized(lock) {
            stepCount = maxOf(stepCount, step)
            if (succeeded && appPkg.isNotBlank() && appPkg != "ai.sol.next") {
                val friendly = ai.sol.next.core.hyper.SolAppPlaybookAtlas.resolveAppName(appPkg)
                    ?.takeIf { it.isNotBlank() } ?: appPkg.substringAfterLast('.')
                _visitedApps += friendly
            }
            newlyCompletedSubgoals.forEach { done ->
                val clean = done.trim().take(64)
                if (clean.isNotEmpty()) {
                    _completedSubgoals += clean
                    _pendingSteps.removeAll { it.equals(clean, ignoreCase = true) || clean.contains(it) || it.contains(clean) }
                }
            }
            if (step % 3 == 0 || newlyCompletedSubgoals.isNotEmpty()) {
                saveCheckpointLocked()
            }
        }
    }

    /** Formats a compact (< 900 char) cross-app memory block pinned into every turn. */
    fun formatPinnedBlock(maxChars: Int = 900): String = synchronized(lock) {
        if (_visitedApps.size < 2 && _extractedFacts.isEmpty() && _completedSubgoals.isEmpty() && _blockersSeen.isEmpty()) {
            return ""
        }
        buildString {
            appendLine("[🧭 跨应用工作记忆 · 第${stepCount}步]")
            if (_visitedApps.isNotEmpty()) {
                appendLine("- 已访问应用: ${_visitedApps.toList().takeLast(8).joinToString(" | ")}")
            }
            if (_extractedFacts.isNotEmpty()) {
                val factsStr = _extractedFacts.values.toList().takeLast(8)
                    .joinToString(" | ") { f -> "${f.key}=${f.value.take(72)}" }
                appendLine("- 已提取事实: $factsStr")
            }
            if (_completedSubgoals.isNotEmpty()) {
                appendLine("- 已完成子目标: ${_completedSubgoals.toList().takeLast(6).joinToString(" ") { "[✓]$it" }}")
            }
            if (_pendingSteps.isNotEmpty()) {
                appendLine("- 待完成步骤: ${_pendingSteps.take(6).joinToString(" ") { "[ ]$it" }}")
            }
            if (_blockersSeen.isNotEmpty()) {
                appendLine("- 曾遇阻碍: ${_blockersSeen.toList().takeLast(3).joinToString(" / ")}")
            }
        }.trim().take(maxChars)
    }

    fun saveCheckpoint(): Boolean = synchronized(lock) { saveCheckpointLocked() }

    private fun saveCheckpointLocked(): Boolean {
        val file = checkpointFile ?: return false
        return runCatching {
            file.parentFile?.mkdirs()
            val state = ScratchpadSnapshot(
                goal = goal,
                stepCount = stepCount,
                completedSubgoals = _completedSubgoals.toList(),
                extractedFacts = _extractedFacts.values.toList(),
                visitedApps = _visitedApps.toList(),
                blockersSeen = _blockersSeen.toList(),
                pendingSteps = _pendingSteps.toList(),
                updatedAtMs = System.currentTimeMillis(),
            )
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(JSON.encodeToString(state))
            if (!tmp.renameTo(file)) {
                file.writeText(JSON.encodeToString(state))
                tmp.delete()
            }
            true
        }.getOrDefault(false)
    }

    fun loadCheckpoint(): Boolean = synchronized(lock) {
        val file = checkpointFile ?: return false
        if (!file.isFile || file.length() <= 2L) return false
        return runCatching {
            val loaded = JSON.decodeFromString<ScratchpadSnapshot>(file.readText())
            if (loaded.goal.isNotBlank() && goal.isNotBlank() &&
                !loaded.goal.equals(goal, ignoreCase = true) &&
                !goal.contains(loaded.goal.take(24))
            ) {
                return false
            }
            stepCount = maxOf(stepCount, loaded.stepCount)
            _completedSubgoals.addAll(loaded.completedSubgoals)
            loaded.extractedFacts.forEach { f -> _extractedFacts[f.key] = f }
            _visitedApps.addAll(loaded.visitedApps)
            _blockersSeen.addAll(loaded.blockersSeen)
            if (_pendingSteps.isEmpty()) _pendingSteps.addAll(loaded.pendingSteps)
            true
        }.getOrDefault(false)
    }

    companion object {
        private val JSON = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    }
}

/**
 * **Structured Pre-Done Truth Verifier (`SolPreDoneTruthVerifier`)**
 *
 * Verifies live screen & OS-observed state before allowing `task_finish(status="done")` across BOTH
 * single-goal and multi-goal tasks — closing the `evidence.isBlank()` bypass while avoiding false
 * rejections on genuine completions or negated prohibitions (`"不要下单付款"`).
 */
object SolPreDoneTruthVerifier {
    enum class OutcomeType {
        MESSAGE_SENT,
        ALARM_OR_TIMER_SET,
        SETTING_TOGGLED,
        CART_OR_SOCIAL_MUTATION,
        SEARCH_EXECUTED,
        FORM_OR_NOTE_SAVED,
        INFO_EXTRACTED,
        GENERAL_ACTION,
    }

    data class Verdict(
        val passed: Boolean,
        val outcomeType: OutcomeType,
        val missingProof: String = "",
    )

    private val NEGATED_CLAUSE_RE = Regex(
        "[（(]?\\s*(?:不要|请勿|切勿|无需|不用|暂不|先不|千万别|别|不可|不得|仅查看不|只看不)\\s*[^，,。；;\\n）)]*[）)]?",
    )
    private val READONLY_LOOKUP_RE = Regex(
        "(?:查看|查询|看看|看一看|看下|看|查|翻看|翻阅|浏览|读|统计|核对|整理|总结|分析)(?:一下|看|全部|所有|我的|已|这条|这个|该)?(?:收藏|关注|下载记录|订单|预约|分享记录|消息|聊天记录|通知|热评|最新评论|评论区?|留言)|(?:热评|最新评论|评论区)",
    )

    private val MESSAGE_SEND_RE = Regex("(发消息|发微信|发短信|发个|发一条|回复|发给|告诉.{1,10}说|评论)")
    private val ICON_TOGGLE_SOCIAL_RE = Regex("(点赞|点个赞|收藏|关注|加入购物车|加购)")
    private val ICON_TAP_TIMELINE_RE = Regex(
        "(赞|心|收藏|关注|加购|购物车|like|fav|star|follow|cart|#\\d+|\\d+,\\s*\\d+)",
        RegexOption.IGNORE_CASE,
    )
    private val EXPLICIT_NON_NUMERIC_FINDING_RE = Regex(
        "(免费|暂无|未找到|无结果|已下架|无库存|缺货|售罄|已售罄|不收费|没有找到|未查到|无数据|暂未公布|未上架)",
    )
    private val ALARM_NOUN_RE = Regex("(闹钟|倒计时|计时器)")
    private val ALARM_VERB_RE = Regex("(设|定|建|调|开|加)")
    private val TOGGLE_VERB_RE = Regex("(开启|打开|关闭|关掉|切换|调高|调低|调到|设为|静音|取消静音|开启免打扰|关闭免打扰|开启飞行模式|关闭飞行模式)", RegexOption.IGNORE_CASE)
    private val TOGGLE_NOUN_RE = Regex("(开关|模式|蓝牙|Wi-?Fi|音量|亮度|通知|定位|热点|省电|深色|暗黑|浅色|静音|振动|飞行模式)", RegexOption.IGNORE_CASE)
    private val OPEN_SETTINGS_APP_ONLY_RE = Regex("打开(?:系统)?设置")
    private val CART_SOCIAL_RE = Regex("(加入购物车|加购|收藏|点赞|关注|预约|挂号|发布)")
    private val SEARCH_RE = Regex("(搜索|搜一下|搜一搜|查找|比价|对比)")
    private val FORM_SAVE_RE = Regex("(写备忘|记下来|建日程|添加日程|填写|填表|保存)")
    private val INFO_QUERY_RE = Regex(
        "(查一下|看看|告诉我|汇总|整理|比价|多少钱|天气|几点|余额|账单|总价|多少笔|几度|多少度|气温|空气质量|AQI|汇率|股价|是否下雨|下不下雨|会不会下雨|(?:温度|湿度|概率|指数|评分)(?:是多少|多少|几|如何|怎么样))",
        RegexOption.IGNORE_CASE,
    )
    private val NUMERIC_INFO_QUERY_RE = Regex(
        "(几度|多少度|气温|温度|湿度|概率|空气质量|AQI|指数|价格|多少钱|比价|几点|评分|余额|账单|总价|多少笔|排名|汇率|股价)",
        RegexOption.IGNORE_CASE,
    )
    private val WEATHER_QUERY_RE = Regex("(天气|下雨|降雨|下雪|降雪|晴|阴|多云|台风|雾霾)")
    private val QUALITATIVE_WEATHER_RE = Regex("(晴|阴|多云|雨|雪|雷|风|雾|霾|无雨|有雨|下雨|不下雨)")
    private val WEATHER_SCREEN_EVIDENCE_RE = Regex(
        "(天气|预报|气象|降水|气温|温度|湿度|空气质量|AQI|°|℃|℉|weather|forecast)",
        RegexOption.IGNORE_CASE,
    )

    fun classifyGoal(goal: String): Set<OutcomeType> {
        val active = READONLY_LOOKUP_RE.replace(NEGATED_CLAUSE_RE.replace(goal, " "), " ")
        val toggleCheckText = OPEN_SETTINGS_APP_ONLY_RE.replace(active, " ")
        val types = linkedSetOf<OutcomeType>()
        if (MESSAGE_SEND_RE.containsMatchIn(active)) {
            types += OutcomeType.MESSAGE_SENT
        }
        if (ALARM_NOUN_RE.containsMatchIn(active) && ALARM_VERB_RE.containsMatchIn(active)) {
            types += OutcomeType.ALARM_OR_TIMER_SET
        }
        if (TOGGLE_VERB_RE.containsMatchIn(toggleCheckText) && TOGGLE_NOUN_RE.containsMatchIn(toggleCheckText)) {
            types += OutcomeType.SETTING_TOGGLED
        }
        if (CART_SOCIAL_RE.containsMatchIn(active)) {
            types += OutcomeType.CART_OR_SOCIAL_MUTATION
        }
        if (SEARCH_RE.containsMatchIn(active)) {
            types += OutcomeType.SEARCH_EXECUTED
        }
        if (FORM_SAVE_RE.containsMatchIn(active)) {
            types += OutcomeType.FORM_OR_NOTE_SAVED
        }
        if (INFO_QUERY_RE.containsMatchIn(active)) {
            types += OutcomeType.INFO_EXTRACTED
        }
        if (types.isEmpty()) types += OutcomeType.GENERAL_ACTION
        return types
    }

    internal fun verify(
        goal: String,
        summary: String,
        liveSnap: UiSnapshot?,
        lastDiff: UiStateDiff?,
        taskRun: SolTaskRun,
        stepTimeline: List<String>,
        notes: Map<String, String>,
        everExecutedAction: Boolean = true,
    ): Verdict {
        val types = classifyGoal(goal)
        val snapText = buildString {
            liveSnap?.elements?.forEach { el ->
                append(el.displayName).append(' ')
                if (el.checkable) append(if (el.checked) "[ON] " else "[OFF] ")
                if (el.selected) append("[SEL] ")
            }
            if (!liveSnap?.ocrSummary.isNullOrBlank()) append(liveSnap?.ocrSummary)
        }
        val timelineText = stepTimeline.joinToString("\n")
        val combinedObserved = "$snapText\n$timelineText"
        val missingReasons = mutableListOf<String>()

        for (t in types) {
            when (t) {
                OutcomeType.MESSAGE_SENT -> {
                    val inputStillHoldingDraft = liveSnap?.focusedInput?.text?.isNotBlank() == true
                    val hasSendProof = taskRun.hasVerifiedSend() ||
                        Regex("(已发送|发送成功|✓.*发送|ui_click\\([^)]*发送[^)]*\\)✓|ui_type\\([^)]*\\)✓Δ|bubble_verified|submitted|通知栏零界面直回|已推送)").containsMatchIn(combinedObserved)
                    if (!hasSendProof || inputStillHoldingDraft) {
                        missingReasons += "消息尚未确认发出（${if (inputStillHoldingDraft) "输入框仍有未发送草稿文本" else "未检测到发送动作与发出气泡证据"}）"
                    }
                }
                OutcomeType.ALARM_OR_TIMER_SET -> {
                    val hasAlarmProof = taskRun.hasVerifiedEffect() ||
                        Regex("(AlarmClock|闹钟.*已|已开启|\\[ON\\]|小时.*分钟后响铃|已设置闹钟|倒计时|已创建.*闹钟|semantic\\(alarm)")
                            .containsMatchIn(combinedObserved)
                    if (!hasAlarmProof) {
                        missingReasons += "屏幕与系统记录中未见到目标闹钟/倒计时已开启的实证（例如 [ON] 状态或「×小时后响铃」提示）"
                    }
                }
                OutcomeType.SETTING_TOGGLED -> {
                    val activeGoal = NEGATED_CLAUSE_RE.replace(goal, " ")
                    val wantsOn = Regex("(开启|打开)").containsMatchIn(activeGoal) && !Regex("(关闭|关掉)").containsMatchIn(activeGoal)
                    val wantsOff = Regex("(关闭|关掉)").containsMatchIn(activeGoal) && !Regex("(开启|打开)").containsMatchIn(activeGoal)
                    val stateDiffMatches = lastDiff?.stateChanges?.any { sc ->
                        when {
                            wantsOn -> sc.contains("OFF->ON")
                            wantsOff -> sc.contains("ON->OFF")
                            else -> true
                        }
                    } == true
                    val hasStateProof = taskRun.hasVerifiedEffect() || stateDiffMatches || when {
                        wantsOn -> Regex("(\\[ON\\]|已开启|已打开|已连接|已启用|已切换为?深色)").containsMatchIn(combinedObserved)
                        wantsOff -> Regex("(\\[OFF\\]|已关闭|已断开|已停用|已切换为?浅色)").containsMatchIn(combinedObserved)
                        else -> (lastDiff?.changed == true) || everExecutedAction
                    }
                    if (!hasStateProof) {
                        missingReasons += "未在当前屏幕状态中核实目标开关已切换到预期状态（[ON]/[OFF]）"
                    }
                }
                OutcomeType.CART_OR_SOCIAL_MUTATION -> {
                    val activeGoal = READONLY_LOOKUP_RE.replace(NEGATED_CLAUSE_RE.replace(goal, " "), " ")
                    val isIconToggleSocial = ICON_TOGGLE_SOCIAL_RE.containsMatchIn(activeGoal)
                    val hasTimelineToggleTap = stepTimeline.any { s ->
                        (s.contains("ui_click(") || s.contains("ui_action_chain(") || s.contains("ui_tap_sequence(")) &&
                            (s.contains("✓") || s.contains("Δ")) &&
                            (ICON_TAP_TIMELINE_RE.containsMatchIn(s) || lastDiff?.changed == true)
                    }
                    val hasMutProof = taskRun.hasVerifiedEffect() ||
                        Regex("(已加入购物车|加购成功|已收藏|已赞|已点赞|已关注|互相关注|已预约|保存成功|已保存|发布成功|提交成功|\\[SEL\\])")
                            .containsMatchIn(combinedObserved) ||
                        (isIconToggleSocial && ((everExecutedAction && lastDiff?.changed == true) || hasTimelineToggleTap))
                    if (!hasMutProof) {
                        missingReasons += "未在实时屏幕或执行记录中看到操作生效回执（如「已加入购物车/已收藏/已保存/已关注」）"
                    }
                }
                OutcomeType.SEARCH_EXECUTED -> {
                    val executedSearchAction = stepTimeline.any { s ->
                        (s.contains("ui_type(") || s.contains("ui_compound_action(") || s.contains("app_open(")) && s.contains("✓")
                    }
                    val hasSearchProof = taskRun.hasVerifiedQuery() ||
                        (taskRun.hasVerifiedTyped() && (lastDiff?.changed == true || snapText.isNotBlank())) ||
                        (executedSearchAction && (lastDiff?.changed == true || snapText.isNotBlank())) ||
                        Regex("(搜索结果|综合|销量|价格|相关结果|条结果|筛选)").containsMatchIn(snapText) ||
                        notes.isNotEmpty()
                    if (!hasSearchProof) {
                        missingReasons += "未确认已提交搜索并加载出搜索结果列表"
                    }
                }
                OutcomeType.INFO_EXTRACTED -> {
                    val activeGoal = NEGATED_CLAUSE_RE.replace(goal, " ")
                    val wantsNumbers = NUMERIC_INFO_QUERY_RE.containsMatchIn(activeGoal)
                    val trimmedSummary = summary.trim()
                    val hasDigits = Regex("\\d").containsMatchIn(trimmedSummary) ||
                        notes.values.any { Regex("\\d").containsMatchIn(it) }
                    val hasExplicitNonNumeric = EXPLICIT_NON_NUMERIC_FINDING_RE.containsMatchIn(trimmedSummary) ||
                        notes.values.any { EXPLICIT_NON_NUMERIC_FINDING_RE.containsMatchIn(it) }
                    val isQualitativeWeatherQuery = !wantsNumbers && WEATHER_QUERY_RE.containsMatchIn(activeGoal)
                    val hasQualitativeWeatherAnswer = QUALITATIVE_WEATHER_RE.containsMatchIn(trimmedSummary) ||
                        notes.values.any { QUALITATIVE_WEATHER_RE.containsMatchIn(it) }
                    val screenSupportsWeather = snapText.isBlank() ||
                        QUALITATIVE_WEATHER_RE.containsMatchIn(snapText) ||
                        WEATHER_SCREEN_EVIDENCE_RE.containsMatchIn("$snapText ${liveSnap?.pkg.orEmpty()}") ||
                        notes.values.any { QUALITATIVE_WEATHER_RE.containsMatchIn(it) }
                    val hasConcreteInfo = when {
                        wantsNumbers -> (trimmedSummary.length >= 2 || notes.isNotEmpty()) && (hasDigits || hasExplicitNonNumeric)
                        isQualitativeWeatherQuery -> trimmedSummary.length >= 2 &&
                            ((hasQualitativeWeatherAnswer && screenSupportsWeather) || hasDigits)
                        else -> trimmedSummary.length >= 10 || (trimmedSummary.length >= 4 && notes.isNotEmpty())
                    }
                    if (!hasConcreteInfo) {
                        missingReasons += when {
                            wantsNumbers -> "用户要求查询具体数值/价格/信息，但最终回复缺少真实提取到的数字数据"
                            isQualitativeWeatherQuery -> "用户要求查询天气情况，但最终回复缺少屏幕支持的明确天气结论（如晴/阴/多云/有雨/无雨）"
                            else -> "用户要求查询具体数值/价格/信息，但最终回复缺少真实提取到的数据"
                        }
                    }
                }
                OutcomeType.FORM_OR_NOTE_SAVED -> {
                    val hasSaveProof = taskRun.hasVerifiedEffect() ||
                        Regex("(已保存|保存成功|已创建|已添加|日程已|备注已|已导出)").containsMatchIn(combinedObserved)
                    if (!hasSaveProof) {
                        missingReasons += "未检测到表单/备忘/日程已保存成功的界面回执"
                    }
                }
                OutcomeType.GENERAL_ACTION -> Unit
            }
        }

        return if (missingReasons.isEmpty()) {
            Verdict(passed = true, outcomeType = types.first())
        } else {
            Verdict(
                passed = false,
                outcomeType = types.first(),
                missingProof = missingReasons.joinToString("；"),
            )
        }
    }
}
