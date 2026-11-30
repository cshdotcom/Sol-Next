/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
 */

package ai.sol.next.core.rsi

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Sol-Next Google RSI 2.0 Engine:
 *   - SIM (Self-Improvement Memory — Google DeepMind / Cloud AI CRSI)
 *   - Dream-RSI (Off-Policy Replay World Simulator)
 *   - AlphaEvolve Strict Non-Regression Fitness Gate
 *   - Level-2 Workflow-to-Skill Compiler: promotes repeated successful multi-step workflows
 *     into deterministic System-0 skills (< 50 ms execution, 0 LLM tokens!).
 */
class RsiSkillCompiler(
    private val storeFile: File,
    private val semanticRouter: ((query: String, candidates: List<String>, minScore: Float) -> SolLocalSemanticRouter.Decision)? = null,
) {
    companion object {
        private const val MAX_EPISODES = 300
        private const val MAX_SKILLS = 160
        private const val MIN_EVOLVE_GAIN = 0.015f
        private const val COMPILE_THRESHOLD = 2
        private val ONE_SHOT_SAFE_TOOLS = setOf("os_semantic_action", "os_batch_actions")
        private val FILLER_REGEX = Regex(
            "(请在后台虚拟手机中|请在后台|帮我|请帮我|麻烦|一下|简要总结|并总结|并简要总结|总结一下|看看|查看|打开系统设置|系统设置里的|系统设置中的|里的|中的|的|里|please|can you|could you|help me)",
            RegexOption.IGNORE_CASE,
        )
        private val SLOT_PLACEHOLDER_REGEX = Regex("""\{slot_(\d+)\}""")
        private val DYNAMIC_TEXT_STRIP_REGEX = Regex("""["“”][^"“”]{0,80}["“”]|\b\d{1,4}[:：./-]\d{1,2}\b|\b\d{2,}\b""")
        private val SENSITIVE_NO_COMPILE_REGEX = Regex(
            """(转账|汇款|付款|支付|扣款|买单|下单付款|确认支付|删库|删除全部|清空全部|注销账号|格式化|恢复出厂|密码|验证码|银行卡|cvv|pin码)""",
            RegexOption.IGNORE_CASE,
        )
        private val RESERVED_JSON_KEYS = setOf(
            "text", "query", "target", "message", "sender", "number", "app", "action", "tool",
            "id", "x", "y", "x1", "y1", "x2", "y2", "ms", "url", "submit", "clear", "direction",
            "steps", "dsl", "kind", "op", "domain", "value", "true", "false", "null",
        )

        /**
         * Fast (< 0.1ms) 64-bit FNV-1a ViewHierarchy structural hash:
         * Hashes `(pkg, activity, structural skeleton)` while deliberately stripping dynamic text,
         * timestamps, and counts so identical screens hash identically while App redesigns or
         * unexpected popups immediately change the hash!
         */
        fun computeViewHierarchyHash(
            pkg: String,
            activity: String,
            structuralLines: List<String>,
        ): String {
            var h = 0xcbf29ce484222325UL
            val prime = 0x100000001b3UL
            fun mix(s: String) {
                for (ch in s) {
                    h = (h xor ch.code.toULong()) * prime
                }
                h = (h xor 0x1fUL) * prime
            }
            mix(pkg.trim().lowercase())
            mix(activity.trim().substringAfterLast('.').lowercase())
            for (raw in structuralLines.take(48)) {
                val skeleton = DYNAMIC_TEXT_STRIP_REGEX.replace(raw.trim(), "#")
                    .replace(Regex("""@\s*\d+\s*,\s*\d+"""), "@#")
                    .replace(Regex("""\s+"""), " ")
                    .trim()
                if (skeleton.isNotEmpty()) mix(skeleton)
            }
            return h.toString(16).padStart(16, '0')
        }
    }

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = false
    }

    @Serializable
    data class SkillStep(
        val tool: String,
        val argsJson: String,
        val expectedActivity: String = "",
        val expectedHierarchyHash: String = "",
        val targetResourceId: String = "",
        val relativeTopology: String = "",
        val postContract: String = "", // TYPE_READBACK | SEND_BUBBLE | DHASH_CHANGED | ""
    )

    @Serializable
    data class CompiledSkill(
        val id: String,
        val normalizedIntent: String,
        val displayTitle: String,
        val steps: List<SkillStep>,
        val hits: Int = 0,
        val successes: Int = 0,
        val avgLatencyMs: Long = 35L,
        val compiledAtMs: Long = 0L,
        val screenBucket: String = "",
        val intentTemplate: String = "",
        val paramSlots: List<String> = emptyList(),
        val version: Int = 1,
        val consecutiveFailures: Int = 0,
    )

    data class MatchedSkillExecution(
        val skill: CompiledSkill,
        val boundSteps: List<SkillStep>,
        val bindings: Map<String, String> = emptyMap(),
        val matchKind: String = "EXACT",
    )

    data class StateCheckResult(
        val matched: Boolean,
        val mismatchKind: String = "NONE", // NONE | ACTIVITY_DRIFT | HIERARCHY_DRIFT
        val reason: String = "",
    )

    @Serializable
    data class TimingGenome(
        val signature: String,
        val generation: Int = 1,
        val fitness: Float = 0.55f,
        val samples: Int = 0,
        val leadMs: Float = 36f,
        val stepSettleMs: Long = 160L,
    )

    @Serializable
    data class RsiEpisode(
        val tsMs: Long,
        val normalizedIntent: String,
        val rawIntent: String,
        val lane: String,
        val routedModel: String,
        val latencyMs: Long,
        val success: Boolean,
        val reward: Float,
        val usedSystem0Skill: Boolean,
        val steps: List<SkillStep> = emptyList(),
        val lesson: String = "",
    )

    @Serializable
    private data class SimState(
        val version: String = "sol-next-rsi-2.0",
        val generation: Int = 1,
        val promotions: Int = 0,
        val tokensSavedEstimate: Long = 0L,
        val skills: Map<String, CompiledSkill> = emptyMap(),
        val genomes: Map<String, TimingGenome> = emptyMap(),
        val episodes: List<RsiEpisode> = emptyList(),
    )

    data class Snapshot(
        val generation: Int = 1,
        val totalEpisodes: Int = 0,
        val promotions: Int = 0,
        val compiledSkillCount: Int = 0,
        val tokensSavedEstimate: Long = 0L,
        val avgFitnessPct: Int = 55,
        val skills: List<CompiledSkill> = emptyList(),
        val recentLessons: List<String> = emptyList(),
        val lastRouteUs: Long = 0L,
        val lastRouteConfidence: Float = 0f,
        val semanticRouterHits: Long = 0L,
    )

    private val lock = Any()
    private var state: SimState = load()
    @Volatile private var lastRouteUs: Long = 0L
    @Volatile private var lastRouteConfidence: Float = 0f
    @Volatile private var semanticRouterHits: Long = 0L
    private val _snapshot = MutableStateFlow(buildSnapshot(state))
    val snapshot: StateFlow<Snapshot> = _snapshot.asStateFlow()

    fun normalizeIntent(raw: String): String =
        FILLER_REGEX.replace(raw.trim().lowercase(), " ")
            .replace(Regex("[\\p{Punct}\\s，。！？、：；“”‘’（）()]+"), " ")
            .trim()

    private fun bigrams(s: String): Set<String> {
        val compact = s.replace(" ", "")
        if (compact.length < 2) return setOf(compact)
        return (0 until compact.length - 1).mapTo(LinkedHashSet()) { compact.substring(it, it + 2) }
    }

    private fun intentSimilarity(a: String, b: String): Float {
        if (a == b) return 1f
        if (a.length >= 4 && b.length >= 4 && (a in b || b in a)) return 0.85f
        val ba = bigrams(a)
        val bb = bigrams(b)
        if (ba.isEmpty() || bb.isEmpty()) return 0f
        val inter = ba.count { it in bb }.toFloat()
        val union = (ba.size + bb.size - inter).coerceAtLeast(1f)
        return inter / union
    }

    /**
     * System-0 zero-token skill lookup (< 1 ms in Rust v3.10 BM25 + Bigram + Synonym router),
     * intercepting frequent commands before DeepSeek-Flash with strict on/off polarity protection.
     */
    fun matchCompiledSkill(userIntent: String, screenBucket: String = ""): CompiledSkill? =
        matchCompiledSkillWithBindings(userIntent, screenBucket)?.skill

    /**
     * Foldable-bucketed JIT System-0 matcher with automatic parameter slot binding:
     * 1. Exact `(screenBucket, norm)` or bucket-agnostic `norm` match;
     * 2. Parameterized JIT state-machine template match (`intentTemplate` with `{slot_0}`..`{slot_n}`),
     *    substituting live arguments cleanly into `boundSteps`;
     * 3. Semantic router fuzzy match with strict parameter + foldable screenBucket compatibility.
     */
    fun matchCompiledSkillWithBindings(
        userIntent: String,
        screenBucket: String = "",
    ): MatchedSkillExecution? = synchronized(lock) {
        val norm = normalizeIntent(userIntent)
        if (norm.length < 2 || state.skills.isEmpty()) return null
        val cleanBucket = screenBucket.trim()

        fun bucketCompatible(skill: CompiledSkill): Boolean =
            cleanBucket.isEmpty() || skill.screenBucket.isEmpty() || skill.screenBucket == cleanBucket

        // 1. Exact key match (prefer bucket-specific key first, then universal key)
        val bucketKey = if (cleanBucket.isNotEmpty()) "$cleanBucket::$norm" else ""
        val exactHit = (if (bucketKey.isNotEmpty()) state.skills[bucketKey] else null)
            ?: state.skills[norm]?.takeIf { bucketCompatible(it) }
        if (exactHit != null && exactHit.paramSlots.isEmpty()) {
            lastRouteUs = 15L
            lastRouteConfidence = 1.0f
            semanticRouterHits++
            _snapshot.value = buildSnapshot(state)
            return MatchedSkillExecution(exactHit, exactHit.steps, emptyMap(), "EXACT")
        }

        // 2. Parameterized JIT template match (0 LLM, 0 OCR, 0 screenshots!)
        val candidates = state.skills.values.filter { bucketCompatible(it) }
        val rawTrim = userIntent.trim()
        for (skill in candidates) {
            if (skill.intentTemplate.isBlank() || skill.paramSlots.isEmpty()) continue
            val bindings = extractTemplateBindings(rawTrim, skill.intentTemplate, skill.paramSlots)
                ?: extractTemplateBindings(norm, skill.intentTemplate, skill.paramSlots)
                ?: continue
            val boundSteps = bindStepArguments(skill.steps, bindings)
            lastRouteUs = 24L
            lastRouteConfidence = 0.98f
            semanticRouterHits++
            _snapshot.value = buildSnapshot(state)
            return MatchedSkillExecution(skill, boundSteps, bindings, "JIT_PARAM_TEMPLATE")
        }

        // 3. Semantic fuzzy match over non-parameterized bucket-compatible skills
        val nonParamList = candidates.filter { it.paramSlots.isEmpty() }
        if (nonParamList.isEmpty()) return null
        val candidateTexts = nonParamList.map { "${it.displayTitle} ${it.normalizedIntent}".trim() }
        val decision = semanticRouter?.invoke(userIntent, candidateTexts, 0.52f)
            ?: SolLocalSemanticRouter.route(userIntent, candidateTexts, 0.52f)
        lastRouteUs = decision.elapsedUs
        lastRouteConfidence = decision.confidence
        if (decision.bestIndex in nonParamList.indices) {
            val matched = nonParamList[decision.bestIndex]
            if (!areSkillParametersCompatible(userIntent, matched)) {
                return null
            }
            semanticRouterHits++
            _snapshot.value = buildSnapshot(state)
            return MatchedSkillExecution(matched, matched.steps, emptyMap(), "SEMANTIC")
        }
        return null
    }

    /** Verifies a compiled state-machine step's expected Activity + ViewHierarchy structural hash. */
    fun verifyStepState(
        step: SkillStep,
        observedActivity: String,
        observedHierarchyHash: String,
    ): StateCheckResult {
        val expAct = step.expectedActivity.trim().substringAfterLast('.')
        val obsAct = observedActivity.trim().substringAfterLast('.')
        if (expAct.isNotEmpty() && obsAct.isNotEmpty() && !expAct.equals(obsAct, ignoreCase = true)) {
            return StateCheckResult(
                matched = false,
                mismatchKind = "ACTIVITY_DRIFT",
                reason = "预期页面 $expAct 与当前 $obsAct 不一致（可能弹出意外弹窗或 App 改版）",
            )
        }
        val expHash = step.expectedHierarchyHash.trim()
        val obsHash = observedHierarchyHash.trim()
        if (expHash.isNotEmpty() && obsHash.isNotEmpty() && !expHash.equals(obsHash, ignoreCase = true)) {
            return StateCheckResult(
                matched = false,
                mismatchKind = "HIERARCHY_DRIFT",
                reason = "页面结构哈希漂移（expected=$expHash vs observed=$obsHash）",
            )
        }
        return StateCheckResult(matched = true)
    }

    /**
     * Automatically distills a verified multi-step trajectory into a parameterized deterministic
     * state-machine [CompiledSkill] inside System-0 (extracting variable arguments into `{slot_0}`,
     * `{slot_1}` and isolating by foldable [screenBucket]).
     */
    fun distillTrajectory(
        rawIntent: String,
        steps: List<SkillStep>,
        screenBucket: String = "",
        forcePromote: Boolean = false,
    ): CompiledSkill? = synchronized(lock) {
        if (steps.isEmpty()) return null
        if (!forcePromote && SENSITIVE_NO_COMPILE_REGEX.containsMatchIn(rawIntent)) return null
        val norm = normalizeIntent(rawIntent)
        if (norm.length < 2) return null
        val cleanBucket = screenBucket.trim()

        val (template, slots, parameterizedSteps) = extractParameterizedTemplate(rawIntent.trim(), steps)
        val templateNormKey = if (template.isNotBlank() && slots.isNotEmpty()) {
            normalizeIntent(template.replace(SLOT_PLACEHOLDER_REGEX, " _slot_ "))
        } else {
            norm
        }
        val storageKey = if (cleanBucket.isNotEmpty()) "$cleanBucket::$templateNormKey" else templateNormKey

        val matchingCount = state.episodes.count { ep ->
            ep.success && (
                ep.normalizedIntent == norm ||
                    (slots.isNotEmpty() && extractTemplateBindings(ep.rawIntent, template, slots) != null)
                )
        }
        val requiredHits = if (forcePromote || steps.all { it.tool in ONE_SHOT_SAFE_TOOLS }) 1 else COMPILE_THRESHOLD
        if (!forcePromote && matchingCount < requiredHits) return null

        val prev = state.skills[storageKey]
        val compiled = CompiledSkill(
            id = prev?.id ?: "skill-${storageKey.hashCode().toUInt().toString(16)}",
            normalizedIntent = templateNormKey,
            displayTitle = if (slots.isNotEmpty()) template.take(36) else rawIntent.trim().take(28),
            steps = parameterizedSteps,
            hits = prev?.hits ?: 0,
            successes = prev?.successes ?: 0,
            avgLatencyMs = (parameterizedSteps.size * 42L).coerceAtLeast(25L),
            compiledAtMs = System.currentTimeMillis(),
            screenBucket = cleanBucket,
            intentTemplate = if (slots.isNotEmpty()) template else "",
            paramSlots = slots,
            version = (prev?.version ?: 0) + 1,
            consecutiveFailures = 0,
        )
        state = state.copy(
            generation = state.generation + 1,
            promotions = state.promotions + 1,
            skills = trimSkillsMap(state.skills + (storageKey to compiled)),
        )
        persistLocked()
        _snapshot.value = buildSnapshot(state)
        return compiled
    }

    /**
     * In-place hot update of a drifted/degraded System-0 skill after cloud LLM successfully
     * replanned around an App redesign or unexpected modal — restoring 0-LLM speed on the next run!
     */
    fun hotUpdateSkill(
        skillId: String,
        rawIntent: String,
        newSteps: List<SkillStep>,
        screenBucket: String = "",
    ): CompiledSkill? = synchronized(lock) {
        if (newSteps.isEmpty()) return null
        val existingEntry = state.skills.entries.firstOrNull { it.value.id == skillId }
        val cleanBucket = screenBucket.trim().ifEmpty { existingEntry?.value?.screenBucket.orEmpty() }
        val (template, slots, parameterizedSteps) = extractParameterizedTemplate(rawIntent.trim(), newSteps)
        val key = existingEntry?.key ?: run {
            val baseNorm = normalizeIntent(rawIntent)
            if (cleanBucket.isNotEmpty()) "$cleanBucket::$baseNorm" else baseNorm
        }
        val prev = existingEntry?.value
        val updated = CompiledSkill(
            id = prev?.id ?: skillId,
            normalizedIntent = prev?.normalizedIntent ?: normalizeIntent(rawIntent),
            displayTitle = if (slots.isNotEmpty()) template.take(36) else (prev?.displayTitle ?: rawIntent.trim().take(28)),
            steps = parameterizedSteps,
            hits = prev?.hits ?: 0,
            successes = prev?.successes ?: 0,
            avgLatencyMs = (parameterizedSteps.size * 42L).coerceAtLeast(25L),
            compiledAtMs = System.currentTimeMillis(),
            screenBucket = cleanBucket,
            intentTemplate = if (slots.isNotEmpty()) template else prev?.intentTemplate.orEmpty(),
            paramSlots = if (slots.isNotEmpty()) slots else prev?.paramSlots.orEmpty(),
            version = (prev?.version ?: 1) + 1,
            consecutiveFailures = 0,
        )
        state = state.copy(
            generation = state.generation + 1,
            promotions = state.promotions + 1,
            skills = state.skills + (key to updated),
        )
        persistLocked()
        _snapshot.value = buildSnapshot(state)
        return updated
    }

    /** Records a replay failure / structural drift on a compiled skill, demoting it after 2 consecutive misses. */
    fun recordSkillDrift(skillId: String): Boolean = synchronized(lock) {
        val entry = state.skills.entries.firstOrNull { it.value.id == skillId } ?: return false
        val nextFails = entry.value.consecutiveFailures + 1
        val nextSkills = state.skills.toMutableMap()
        if (nextFails >= 2) {
            nextSkills.remove(entry.key)
        } else {
            nextSkills[entry.key] = entry.value.copy(
                hits = entry.value.hits + 1,
                consecutiveFailures = nextFails,
            )
        }
        state = state.copy(skills = nextSkills)
        persistLocked()
        _snapshot.value = buildSnapshot(state)
        return nextFails >= 2
    }

    private fun extractParameterizedTemplate(
        rawIntent: String,
        steps: List<SkillStep>,
    ): Triple<String, List<String>, List<SkillStep>> {
        // Discover concrete literals appearing in BOTH step arguments and rawIntent (parameters to lift into slots!)
        val argLiteralRegex = Regex(""""(?:text|query|target|message|sender|number)"\s*:\s*"([^"]{2,60})"""")
        val dslLiteralRegex = Regex("""(?:^|"|\\n|\n|[;；]\s*)(?:t|ct|c|u|wf)\s+([^\\"\n;；]{2,60})""")
        val foundLiterals = LinkedHashSet<String>()

        for (s in steps) {
            for (m in argLiteralRegex.findAll(s.argsJson)) {
                m.groupValues[1].split('|', '｜').map(String::trim).forEach { tok ->
                    if (tok.length in 2..48 && rawIntent.contains(tok, ignoreCase = false)) {
                        foundLiterals += tok
                    }
                }
            }
            for (m in dslLiteralRegex.findAll(s.argsJson)) {
                m.groupValues[1].split('|', '｜').map(String::trim).forEach { tok ->
                    if (tok.length in 2..48 && rawIntent.contains(tok, ignoreCase = false)) {
                        foundLiterals += tok
                    }
                }
            }
        }
        // Exclude generic static UI chrome verbs/app names & system settings nouns from becoming free slots
        val staticChromeLower = setOf(
            "发送", "搜索", "确定", "完成", "保存", "返回", "微信", "钉钉", "飞书", "淘宝", "美团", "小红书", "抖音", "设置", "打开", "点击",
            "wlan", "wifi", "wi-fi", "无线网络", "蓝牙", "bluetooth", "飞行模式", "电池", "存储", "存储空间", "显示", "声音", "通知",
            "热点", "定位", "深色模式", "暗黑模式", "勿扰模式", "闹钟", "计时器", "清理缓存", "新版清理缓存", "旧版清理缓存", "关于本机",
        )
        val candidates = foundLiterals
            .filter { lit ->
                val low = lit.lowercase()
                low !in staticChromeLower &&
                    low !in RESERVED_JSON_KEYS &&
                    !lit.contains("{slot_") &&
                    !lit.contains("}")
            }
            .sortedByDescending { it.length }
            .take(4)
        if (candidates.isEmpty()) return Triple("", emptyList(), steps)

        // Pick non-overlapping spans in rawIntent ordered by position so slot numbering is deterministic
        val chosenSpans = mutableListOf<Triple<Int, Int, String>>()
        for (lit in candidates) {
            val start = rawIntent.indexOf(lit)
            if (start < 0) continue
            val end = start + lit.length
            val overlaps = chosenSpans.any { (s, e, _) -> start < e && end > s }
            if (!overlaps) chosenSpans += Triple(start, end, lit)
        }
        if (chosenSpans.isEmpty()) return Triple("", emptyList(), steps)
        chosenSpans.sortBy { it.first }

        // Reject adjacent slots with zero static separator (ambiguous regex capture!)
        val nonAdjacent = mutableListOf<Triple<Int, Int, String>>()
        for (span in chosenSpans) {
            val prev = nonAdjacent.lastOrNull()
            if (prev != null && rawIntent.substring(prev.second, span.first).trim().isEmpty()) {
                continue
            }
            nonAdjacent += span
        }
        if (nonAdjacent.isEmpty()) return Triple("", emptyList(), steps)

        val sbTemplate = StringBuilder(rawIntent.length + 16)
        val slotNames = mutableListOf<String>()
        val replacements = mutableListOf<Pair<String, String>>()
        var cursor = 0
        nonAdjacent.forEachIndexed { idx, (start, end, lit) ->
            sbTemplate.append(rawIntent, cursor, start)
            val slot = "slot_$idx"
            sbTemplate.append('{').append(slot).append('}')
            slotNames += slot
            replacements += (lit to "{$slot}")
            cursor = end
        }
        sbTemplate.append(rawIntent, cursor, rawIntent.length)
        val template = sbTemplate.toString()

        // Safety gate: template MUST preserve >= 2 static anchor characters outside placeholders,
        // otherwise a bare "{slot_0}" template would match EVERY unrelated user intent!
        val staticAnchor = SLOT_PLACEHOLDER_REGEX.replace(template, "")
            .replace(Regex("""[\s\p{Punct}，。！？、：；“”‘’（）()]+"""), "")
        if (slotNames.isEmpty() || staticAnchor.length < 2) return Triple("", emptyList(), steps)

        // Apply longest literals first and ONLY inside JSON string values (preserving all JSON keys intact!)
        val orderedReplacements = replacements.sortedByDescending { it.first.length }
        val jsonValueRegex = Regex("""("(?:text|query|target|message|sender|number|dsl)"\s*:\s*")((?:[^"\\]|\\.)*)(")""")
        val paramSteps = steps.map { step ->
            val replacedJson = jsonValueRegex.replace(step.argsJson) { m ->
                var v = m.groupValues[2]
                for ((lit, placeholder) in orderedReplacements) {
                    v = v.replace(lit, placeholder)
                }
                "${m.groupValues[1]}$v${m.groupValues[3]}"
            }
            step.copy(argsJson = replacedJson)
        }
        return Triple(template, slotNames, paramSteps)
    }

    private fun extractTemplateBindings(
        intent: String,
        template: String,
        slots: List<String>,
    ): Map<String, String>? {
        val cleanIntent = intent.trim()
        if (template.isBlank() || slots.isEmpty() || cleanIntent.length > 400) return null
        val parts = SLOT_PLACEHOLDER_REGEX.split(template)
        val slotOrder = SLOT_PLACEHOLDER_REGEX.findAll(template).map { "slot_${it.groupValues[1]}" }.toList()
        if (slotOrder.isEmpty() || parts.size != slotOrder.size + 1) return null
        // Reject ambiguous templates with empty static separators between adjacent slots
        for (i in 1 until parts.size - 1) {
            if (parts[i].trim().isEmpty()) return null
        }

        val sepSplit = Regex("""[：:\s]+""")
        val regexStr = buildString {
            append('^')
            parts.forEachIndexed { idx, literal ->
                val segs = sepSplit.split(literal)
                append(segs.joinToString("""[：:\s]*""") { Regex.escape(it) })
                if (idx < slotOrder.size) {
                    append("""(.+?)""")
                }
            }
            append('$')
        }
        val m = runCatching { Regex(regexStr, RegexOption.IGNORE_CASE).matchEntire(cleanIntent) }.getOrNull() ?: return null
        val out = LinkedHashMap<String, String>(slotOrder.size)
        for (i in slotOrder.indices) {
            val v = m.groupValues.getOrNull(i + 1)?.trim().orEmpty()
            if (v.isEmpty() || v.length > 120) return null
            out[slotOrder[i]] = v
        }
        return out
    }

    private fun bindStepArguments(
        steps: List<SkillStep>,
        bindings: Map<String, String>,
    ): List<SkillStep> {
        if (bindings.isEmpty()) return steps
        return steps.map { step ->
            // Single-pass replacement prevents slot-value injection (e.g. a user typing "{slot_1}" in slot_0)
            val bound = SLOT_PLACEHOLDER_REGEX.replace(step.argsJson) { m ->
                val key = "slot_${m.groupValues[1]}"
                val rawVal = bindings[key] ?: return@replace m.value
                escapeJsonStringValue(rawVal)
            }
            step.copy(argsJson = bound)
        }
    }

    private fun escapeJsonStringValue(value: String): String = buildString(value.length + 8) {
        for (ch in value) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (ch.code < 0x20) append(' ') else append(ch)
            }
        }
    }

    /**
     * Prevents stale-parameter System-0 replays: if a compiled skill bakes specific numbers/times/phones
     * or user entities (e.g. contact name "李清照", phone "13900139999", alarm "08:15") that differ from
     * the new [userIntent], reject the fuzzy match so System-2 compiles fresh parameters accurately.
     */
    private fun areSkillParametersCompatible(userIntent: String, skill: CompiledSkill): Boolean {
        val numRegex = Regex("""\d+""")
        val userNums = numRegex.findAll(userIntent).map { it.value.trimStart('0').ifEmpty { "0" } }.toList()
        val skillNums = numRegex.findAll(skill.normalizedIntent).map { it.value.trimStart('0').ifEmpty { "0" } }.toList()
        if (userNums != skillNums) return false

        val userLower = userIntent.lowercase()
        val dslParamRegex = Regex("""(?:^|[;\s])(?:a|sem|semantic)\s+(?:contact|contacts|alarm|timer|calendar|sms|dial)\|([^;"\n]+)""", RegexOption.IGNORE_CASE)
        for (step in skill.steps) {
            val raw = step.argsJson
            for (m in dslParamRegex.findAll(raw)) {
                val tokens = m.groupValues[1].split('|', '｜').map(String::trim).filter { it.length >= 2 }
                for (tok in tokens) {
                    val normTok = tok.trimStart('0').ifEmpty { tok }
                    if (!userLower.contains(tok.lowercase()) && !userLower.contains(normTok.lowercase())) {
                        return false
                    }
                }
            }
            // Guard baked Micro-DSL ct/t literal payloads when skill was not parameterized
            val dslTypeRegex = Regex("""(?:^|"|[;；]\s*)(?:ct\s+[^|"\\;\n]+\||t\s+)([^|"\\;\n]{2,48})""")
            for (tm in dslTypeRegex.findAll(raw)) {
                val lit = tm.groupValues[1].trim()
                if (lit.length >= 2 && !lit.startsWith("{slot_") && !userLower.contains(lit.lowercase())) {
                    return false
                }
            }
            // Guard baked JSON text/target fields (e.g. os_type_text / os_click_and_type / parameterized semantic)
            val textVal = Regex(""""(?:text|target)"\s*:\s*"([^"]{2,60})"""").find(raw)?.groupValues?.getOrNull(1)?.trim()
            if (!textVal.isNullOrEmpty() && !textVal.startsWith("http", ignoreCase = true)) {
                val parts = textVal.split('|', '｜').map(String::trim).filter { it.length >= 2 }
                for (p in parts) {
                    val np = p.trimStart('0').ifEmpty { p }
                    if (!userLower.contains(p.lowercase()) && !userLower.contains(np.lowercase())) {
                        return false
                    }
                }
            }
        }
        return true
    }

    fun timingGenome(signature: String): TimingGenome = synchronized(lock) {
        state.genomes[signature] ?: TimingGenome(signature = signature)
    }

    /**
     * Register pre-compiled cold-start seed skills (e.g., JccSkillPack).
     * Never overwrites an already-compiled / combat-learned skill for the same normalized intent,
     * and does not pollute the episode history.
     */
    fun registerSeedSkills(skills: List<CompiledSkill>): Int = synchronized(lock) {
        if (skills.isEmpty()) return 0
        val nextSkills = state.skills.toMutableMap()
        var added = 0
        val now = System.currentTimeMillis()
        for (raw in skills) {
            val norm = normalizeIntent(raw.normalizedIntent)
            if (norm.length < 2 || raw.steps.isEmpty()) continue
            if (norm in nextSkills) continue
            nextSkills[norm] = raw.copy(
                normalizedIntent = norm,
                avgLatencyMs = raw.avgLatencyMs.takeIf { it > 0L } ?: (raw.steps.size * 45L).coerceAtLeast(25L),
                compiledAtMs = raw.compiledAtMs.takeIf { it > 0L } ?: now,
            )
            added++
        }
        if (added > 0) {
            state = state.copy(skills = nextSkills)
            persistLocked()
            _snapshot.value = buildSnapshot(state)
        }
        added
    }

    /** Record a completed episode, auto-compile recurring workflows into System-0 skills, and evolve. */
    fun recordExecution(
        rawIntent: String,
        lane: String,
        routedModel: String,
        latencyMs: Long,
        success: Boolean,
        usedSystem0Skill: Boolean,
        steps: List<SkillStep>,
        screenBucket: String = "",
    ): CompiledSkill? = synchronized(lock) {
        val norm = normalizeIntent(rawIntent)
        val speedScore = (1f - (latencyMs / 3500f).coerceIn(0f, 1f))
        val reward = ((if (success) 0.65f else 0.10f) + 0.35f * speedScore).coerceIn(0f, 1f)
        val lesson = buildString {
            append(if (usedSystem0Skill) "System-0极速技能" else "$lane/$routedModel")
            append(" · ${latencyMs}ms · ")
            append(if (success) "成功" else "需重试")
            if (steps.isNotEmpty()) append(" (${steps.size}步)")
        }

        val ep = RsiEpisode(
            tsMs = System.currentTimeMillis(),
            normalizedIntent = norm,
            rawIntent = rawIntent.take(80),
            lane = lane,
            routedModel = routedModel,
            latencyMs = latencyMs.coerceAtLeast(1L),
            success = success,
            reward = reward,
            usedSystem0Skill = usedSystem0Skill,
            steps = steps,
            lesson = lesson,
        )

        var nextSkills = state.skills.toMutableMap()
        var nextSaved = state.tokensSavedEstimate
        var newlyCompiled: CompiledSkill? = null
        var nextGen = state.generation
        var nextPromos = state.promotions

        if (usedSystem0Skill) {
            val cleanBucket = screenBucket.trim()
            val bucketKey = if (cleanBucket.isNotEmpty()) "$cleanBucket::$norm" else ""
            val rawTrim = rawIntent.trim()
            val matchEntry = (if (bucketKey.isNotEmpty()) nextSkills.entries.firstOrNull { it.key == bucketKey } else null)
                ?: nextSkills.entries.firstOrNull { it.key == norm }
                ?: nextSkills.entries.firstOrNull { it.value.normalizedIntent == norm }
                ?: nextSkills.entries.firstOrNull { (_, sk) ->
                    sk.paramSlots.isNotEmpty() &&
                        (cleanBucket.isEmpty() || sk.screenBucket.isEmpty() || sk.screenBucket == cleanBucket) &&
                        extractTemplateBindings(rawTrim, sk.intentTemplate, sk.paramSlots) != null
                }
                ?: nextSkills.entries.firstOrNull { intentSimilarity(norm, it.value.normalizedIntent) >= 0.45f }
            matchEntry?.let { (key, existing) ->
                val newHits = existing.hits + 1
                val newOk = existing.successes + if (success) 1 else 0
                val newAvg = ((existing.avgLatencyMs * existing.hits) + latencyMs) / newHits
                val nextConsecFail = if (success) 0 else existing.consecutiveFailures + 1
                if ((!success && nextConsecFail >= 2) || (!success && newHits >= 2 && newOk * 2 < newHits)) {
                    // Self-healing: demote stale compiled skill when app UI changes!
                    nextSkills.remove(key)
                } else {
                    nextSkills[key] = existing.copy(
                        hits = newHits,
                        successes = newOk,
                        avgLatencyMs = newAvg,
                        consecutiveFailures = nextConsecFail,
                    )
                    if (success) nextSaved += 1800L
                }
            }
        }

        val nextEpisodes = (state.episodes + ep).takeLast(MAX_EPISODES)

        // Level-2 Workflow-to-Skill Compiler + Auto Parameter Distillation (Bucket-Isolated):
        //  - Never auto-compile destructive/financial/payment workflows into blind 0-LLM System-0 replays!
        //  - 1-shot promote deterministic OS semantic / batch workflows for instant second-run speedup
        //  - 2-shot promote general UI workflows (or parameterized templates) once proven consistent
        if (success && !usedSystem0Skill && steps.isNotEmpty() && norm.length >= 2 &&
            !SENSITIVE_NO_COMPILE_REGEX.containsMatchIn(rawIntent)
        ) {
            val cleanBucket = screenBucket.trim()
            val (template, slots, paramSteps) = extractParameterizedTemplate(rawIntent.trim(), steps)
            val keyBase = if (slots.isNotEmpty()) {
                normalizeIntent(template.replace(SLOT_PLACEHOLDER_REGEX, " _slot_ "))
            } else {
                norm
            }
            val storageKey = if (cleanBucket.isNotEmpty()) "$cleanBucket::$keyBase" else keyBase
            if (storageKey !in nextSkills && norm !in nextSkills) {
                val requiredHits = if (steps.all { it.tool in ONE_SHOT_SAFE_TOOLS }) 1 else COMPILE_THRESHOLD
                val matching = nextEpisodes.filter { ep ->
                    ep.success && (
                        (ep.normalizedIntent == norm && ep.steps == steps) ||
                            (slots.isNotEmpty() && extractTemplateBindings(ep.rawIntent, template, slots) != null)
                        )
                }
                if (matching.size >= requiredHits) {
                    val compiled = CompiledSkill(
                        id = "skill-${storageKey.hashCode().toUInt().toString(16)}",
                        normalizedIntent = keyBase,
                        displayTitle = if (slots.isNotEmpty()) template.take(36) else rawIntent.trim().take(28),
                        steps = paramSteps,
                        hits = 0,
                        successes = 0,
                        avgLatencyMs = (paramSteps.size * 45L).coerceAtLeast(25L),
                        compiledAtMs = System.currentTimeMillis(),
                        screenBucket = cleanBucket,
                        intentTemplate = if (slots.isNotEmpty()) template else "",
                        paramSlots = slots,
                        version = 1,
                        consecutiveFailures = 0,
                    )
                    nextSkills[storageKey] = compiled
                    newlyCompiled = compiled
                    nextGen++
                    nextPromos++
                }
            }
        }

        // Update timing genome sample stats
        val sig = "lane:$lane"
        val prevG = state.genomes[sig] ?: TimingGenome(signature = sig)
        val n = prevG.samples + 1
        val nextG = prevG.copy(
            samples = n,
            fitness = ((prevG.fitness * prevG.samples) + reward) / n.toFloat(),
        )

        state = state.copy(
            generation = nextGen,
            promotions = nextPromos,
            tokensSavedEstimate = nextSaved,
            skills = trimSkillsMap(nextSkills),
            genomes = state.genomes + (sig to nextG),
            episodes = nextEpisodes,
        )
        if (n % 3 == 0) {
            evolveDreamRsiLocked()
        }
        persistLocked()
        _snapshot.value = buildSnapshot(state)
        return newlyCompiled
    }

    /** Dream-RSI Off-Policy Replay Sweep + AlphaEvolve Strict Non-Regression Fitness Gate. */
    fun evolveDreamRsi(): Int = synchronized(lock) {
        val promoted = evolveDreamRsiLocked()
        persistLocked()
        _snapshot.value = buildSnapshot(state)
        promoted
    }

    private fun evolveDreamRsiLocked(): Int {
        var promoted = 0
        var nextGen = state.generation
        var nextPromos = state.promotions
        val nextGenomes = state.genomes.toMutableMap()

        for ((sig, incumbent) in state.genomes) {
            val lane = sig.removePrefix("lane:")
            val trace = state.episodes.filter { it.lane == lane }.takeLast(32)
            if (trace.size < 3) continue

            val incFit = evaluateGenome(incumbent, trace)
            val failRate = trace.count { !it.success }.toFloat() / trace.size
            val avgLat = trace.map { it.latencyMs }.average().toFloat()
            val targetLead = (avgLat * 0.035f).coerceIn(14f, 90f)
            val cands = listOf(
                incumbent.copy(leadMs = targetLead, stepSettleMs = if (failRate < 0.1f) 110L else 210L),
                incumbent.copy(leadMs = (targetLead * 0.85f).coerceIn(12f, 90f), stepSettleMs = 95L),
                incumbent.copy(leadMs = (targetLead * 1.15f).coerceIn(14f, 90f), stepSettleMs = 185L),
            )
            var best = incumbent
            var bestFit = incFit
            for (c in cands) {
                val sc = evaluateGenome(c, trace)
                if (sc > bestFit) {
                    bestFit = sc
                    best = c
                }
            }
            if (best !== incumbent && bestFit >= incFit + MIN_EVOLVE_GAIN) {
                nextGenomes[sig] = best.copy(generation = incumbent.generation + 1, fitness = bestFit)
                nextGen++
                nextPromos++
                promoted++
            }
        }
        state = state.copy(generation = nextGen, promotions = nextPromos, genomes = nextGenomes)
        return promoted
    }

    private fun evaluateGenome(g: TimingGenome, trace: List<RsiEpisode>): Float {
        var sum = 0f
        for (ep in trace) {
            val idealLead = (ep.latencyMs * 0.035f).coerceIn(14f, 90f)
            val leadAlign = (1f - (abs(g.leadMs - idealLead) / 70f).coerceIn(0f, 1f)) * 0.22f
            val settleBonus = if (ep.success && g.stepSettleMs <= 125L) 0.10f else if (!ep.success && g.stepSettleMs >= 180L) 0.08f else 0f
            sum += (ep.reward * 0.68f + leadAlign + settleBonus).coerceIn(0f, 1f)
        }
        return (sum / trace.size).coerceIn(0f, 1f)
    }

    private fun trimSkillsMap(skills: Map<String, CompiledSkill>): Map<String, CompiledSkill> {
        if (skills.size <= MAX_SKILLS) return skills
        val keep = skills.entries
            .sortedWith(
                compareByDescending<Map.Entry<String, CompiledSkill>> { it.value.successes }
                    .thenByDescending { it.value.compiledAtMs },
            )
            .take(MAX_SKILLS)
        return LinkedHashMap<String, CompiledSkill>(keep.size).apply {
            keep.forEach { put(it.key, it.value) }
        }
    }

    private fun load(): SimState {
        val candidates = listOf(
            storeFile,
            File(storeFile.parentFile, "${storeFile.name}.bak"),
            File(storeFile.parentFile, "${storeFile.name}.tmp"),
        )
        for (cand in candidates) {
            if (!cand.isFile) continue
            val parsed = runCatching { json.decodeFromString<SimState>(cand.readText(Charsets.UTF_8)) }.getOrNull()
            if (parsed != null) return parsed
        }
        return SimState()
    }

    private fun persistLocked() {
        runCatching {
            storeFile.parentFile?.mkdirs()
            val payload = json.encodeToString(state).toByteArray(Charsets.UTF_8)
            val tmp = File(storeFile.parentFile, "${storeFile.name}.tmp")
            val bak = File(storeFile.parentFile, "${storeFile.name}.bak")
            FileOutputStream(tmp).use { fos ->
                fos.write(payload)
                fos.flush()
                runCatching { fos.fd.sync() }
            }
            if (storeFile.isFile && storeFile.length() > 2L) {
                runCatching {
                    Files.copy(storeFile.toPath(), bak.toPath(), StandardCopyOption.REPLACE_EXISTING)
                }
            }
            val moved = runCatching {
                Files.move(tmp.toPath(), storeFile.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                true
            }.getOrElse {
                runCatching {
                    Files.move(tmp.toPath(), storeFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
                    true
                }.getOrDefault(false)
            }
            if (!moved && !tmp.renameTo(storeFile)) {
                storeFile.writeBytes(payload)
                tmp.delete()
            }
        }
    }

    private fun buildSnapshot(s: SimState): Snapshot {
        val avgFit = if (s.genomes.isEmpty()) 0.55f else s.genomes.values.map { it.fitness }.average().toFloat()
        return Snapshot(
            generation = s.generation,
            totalEpisodes = s.episodes.size,
            promotions = s.promotions,
            compiledSkillCount = s.skills.size,
            tokensSavedEstimate = s.tokensSavedEstimate,
            avgFitnessPct = (avgFit * 100f).roundToInt().coerceIn(0, 100),
            skills = s.skills.values.sortedByDescending { it.hits },
            recentLessons = s.episodes.takeLast(5).map { it.lesson }.reversed(),
            lastRouteUs = lastRouteUs,
            lastRouteConfidence = lastRouteConfidence,
            semanticRouterHits = semanticRouterHits,
        )
    }
}
