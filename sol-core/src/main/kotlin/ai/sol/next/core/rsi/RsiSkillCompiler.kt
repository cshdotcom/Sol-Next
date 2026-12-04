/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.core.rsi

import ai.sol.next.core.agent.SolSensitiveGuard
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.roundToInt

/**
 * Sol-Next Google 2026 RSI 3.0 Triad Engine:
 *   - **Dream-RSI** (`arXiv:2609.14858`): Discovery-tree edge recording, shortest-path cycle/no-op
 *     trajectory compression, and zero-LLM off-policy Replay World Simulator.
 *   - **RRSI** (`arXiv:2609.24972`): Regularized Proposer, Anti-Overfitting Critic, ROI Pruner,
 *     and temporally annealed mutation budgets + AlphaEvolve strict non-regression fitness gate.
 *   - **SIM & CRSI** (Continual Cross-Model Self-Improvement Memory): cross-model lesson extraction,
 *     multi-family verification, and automatic negative-transfer regression quarantine.
 *   - Level-2 Workflow-to-Skill Compiler: promotes verified multi-step workflows into deterministic
 *     System-0 skills (< 50 ms execution, 0 LLM tokens!).
 */
class RsiSkillCompiler(
    private val storeFile: File,
    private val semanticRouter: ((query: String, candidates: List<String>, minScore: Float) -> SolLocalSemanticRouter.Decision)? = null,
) {
    companion object {
        private const val MAX_EPISODES = 300
        private const val MAX_SKILLS = 160
        private const val MAX_DISCOVERY_EDGES = 400
        private const val MAX_SIM_MEMORIES = 120
        private const val MAX_CRITIC_STEPS = 14
        private const val MIN_CRITIC_SCORE = 0.45f
        private const val SKILL_PRUNE_GRACE_MS = 600_000L
        private const val MIN_EVOLVE_GAIN = 0.015f
        private const val COMPILE_THRESHOLD = 2
        private val ONE_SHOT_SAFE_TOOLS = setOf("os_semantic_action", "os_batch_actions")
        private val NOOP_INSPECT_OR_WAIT_TOOLS = setOf(
            "ui_wait", "os_wait", "ui_inspect", "os_observe", "os_see_screen", "os_read_screen",
        )
        private val PIXEL_ONLY_TOOLS = setOf(
            "os_tap", "os_tap_coord", "os_long_press", "os_swipe", "os_drag",
            "ui_click", "ui_gesture", "ui_tap_sequence",
        )
        private val SEMANTIC_LANDMARK_TOOLS = setOf(
            "os_open_app", "app_open", "os_deep_link", "os_system_api", "sys_action",
            "os_semantic_action", "os_batch_actions", "os_click_text", "os_type_text",
            "os_click_and_type", "ui_type", "ui_type_text", "ui_input",
            "ui_compound_action", "ui_action_chain", "os_global_action", "ui_navigate", "os_wait_for",
        )
        private val PARAMETER_INPUT_TOOLS = setOf(
            "os_type_text", "os_click_and_type", "ui_type", "ui_type_text", "ui_input",
        )
        private val SEMANTIC_JSON_FIELD_REGEX = Regex(
            """"(?:query|text|target|app|dsl|action|op|domain|url|element_id|id|label|desc|selector|steps|fields_json|fromQuery|toQuery|direction|message|sender|number)"\s*:\s*(?:"[^"]+"|\[[^\]]+\])""",
        )
        private val JCC_CANVAS_ALLOW_REGEX = Regex("""(金铲铲|jkchess)""", RegexOption.IGNORE_CASE)
        private val STRONG_TEACHER_FAMILIES = setOf("claude", "gemini", "gpt")
        private val INTERNAL_SYNTHETIC_MODELS = setOf("sol-rsi-skill", "sol-instant-t0", "android-system-api")
        private val FILLER_REGEX = Regex(
            "(请在后台虚拟手机中|请在后台|帮我|请帮我|麻烦|一下|简要总结|并总结|并简要总结|总结一下|看看|查看|打开系统设置|系统设置里的|系统设置中的|里的|中的|的|里|please|can you|could you|help me)",
            RegexOption.IGNORE_CASE,
        )
        private val SLOT_PLACEHOLDER_REGEX = Regex("""\{slot_(\d+)\}""")
        private val DYNAMIC_TEXT_STRIP_REGEX = Regex("""["“”][^"“”]{0,80}["“”]|\b\d{1,4}[:：./-]\d{1,2}\b|\b\d{2,}\b""")
        private val SENSITIVE_NO_COMPILE_REGEX = Regex(
            """(转账|汇款|付款|支付|扣款|买单|下单付款|确认支付|花呗|白条|删库|删除全部|清空全部|注销账号|格式化|恢复出厂|密码|验证码|银行卡|cvv|pin码|결제|支払う|\b(?:pay\s*now|checkout|place\s*order|pagar|payer|bezahlen)\b)""",
            RegexOption.IGNORE_CASE,
        )
        private val RESERVED_JSON_KEYS = setOf(
            "text", "query", "target", "message", "sender", "number", "app", "action", "tool",
            "id", "x", "y", "x1", "y1", "x2", "y2", "ms", "url", "submit", "clear", "direction",
            "steps", "dsl", "kind", "op", "domain", "value", "true", "false", "null",
        )

        /** Normalizes diverse provider/model IDs into canonical CRSI model families. */
        fun normalizeModelFamily(raw: String): String {
            val low = raw.trim().lowercase()
            if (low.isEmpty()) return "unknown"
            return when {
                "claude" in low || "anthropic" in low -> "claude"
                "gemini" in low -> "gemini"
                "gpt" in low || low.startsWith("o1") || low.startsWith("o3") || low.startsWith("o4") || "openai" in low -> "gpt"
                "deepseek" in low -> "deepseek"
                "qwen" in low -> "qwen"
                "glm" in low || "zhipu" in low -> "glm"
                "doubao" in low || "seed" in low -> "doubao"
                "kimi" in low || "moonshot" in low -> "kimi"
                "local" in low || "ollama" in low || "llama" in low || "gemma" in low || "vllm" in low -> "local"
                else -> low.substringAfterLast('/').substringBefore('-').substringBefore(':').take(20).ifBlank { "unknown" }
            }
        }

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
    data class DiscoveryEdge(
        val fromHash: String,
        val tool: String,
        val argsFingerprint: String,
        val toHash: String,
        val latencyMs: Long,
        val success: Boolean,
        val stepIndex: Int,
    )

    data class CriticVerdict(
        val approved: Boolean,
        val score: Float,
        val reason: String,
        val prunedSteps: List<SkillStep>,
    )

    @Serializable
    data class SimMemoryEntry(
        val id: String,
        val problemCluster: String,
        val rootCause: String,
        val strategy: String,
        val prePrediction: String,
        val observedOutcome: String,
        val sourceModelFamily: String,
        val verifiedModelFamilies: List<String> = emptyList(),
        val successes: Int = 1,
        val regressions: Int = 0,
        val stepSavings: Int = 0,
        val updatedAtMs: Long = 0L,
        val quarantined: Boolean = false,
    )

    @Serializable
    data class TimingGenome(
        val signature: String,
        val generation: Int = 1,
        val fitness: Float = 0.55f,
        val samples: Int = 0,
        val leadMs: Float = 36f,
        val stepSettleMs: Long = 160L,
        val maxBatchActions: Int = 2,
        val skipRedundantInspect: Boolean = true,
        val annealStepScale: Float = 1.0f,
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
        val version: String = "sol-next-rsi-3.0",
        val generation: Int = 1,
        val promotions: Int = 0,
        val tokensSavedEstimate: Long = 0L,
        val skills: Map<String, CompiledSkill> = emptyMap(),
        val genomes: Map<String, TimingGenome> = emptyMap(),
        val episodes: List<RsiEpisode> = emptyList(),
        val discoveryEdges: List<DiscoveryEdge> = emptyList(),
        val simMemories: List<SimMemoryEntry> = emptyList(),
        val stepsPrunedCount: Int = 0,
        val dreamReplaysRun: Int = 0,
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
        val stepsPrunedCount: Int = 0,
        val dreamReplaysRun: Int = 0,
        val simMemoryCount: Int = 0,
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

    private fun isNoopInspectOrWaitStep(step: SkillStep): Boolean =
        step.tool.trim().lowercase() in NOOP_INSPECT_OR_WAIT_TOOLS && step.postContract.isBlank()

    private fun isParameterCarryingInputStep(step: SkillStep): Boolean {
        val toolLow = step.tool.trim().lowercase()
        if (toolLow in PARAMETER_INPUT_TOOLS) return true
        if (SLOT_PLACEHOLDER_REGEX.containsMatchIn(step.argsJson)) return true
        if (toolLow == "ui_compound_action" && (step.argsJson.contains("fill_form") || step.argsJson.contains("\"text\""))) {
            return true
        }
        return false
    }

    private fun hasSemanticLandmark(step: SkillStep): Boolean {
        if (step.targetResourceId.isNotBlank() || step.relativeTopology.isNotBlank() || step.postContract.isNotBlank()) {
            return true
        }
        val toolLow = step.tool.trim().lowercase()
        if (toolLow in SEMANTIC_LANDMARK_TOOLS) return true
        if (toolLow !in PIXEL_ONLY_TOOLS && toolLow !in NOOP_INSPECT_OR_WAIT_TOOLS) return true
        return SEMANTIC_JSON_FIELD_REGEX.containsMatchIn(step.argsJson)
    }

    private fun canonicalArgsKey(argsJson: String): String =
        argsJson.replace(Regex("""\s+"""), "").trim()

    /**
     * **Dream-RSI (`arXiv:2609.14858`) Shortest-Path Trajectory Compression**:
     *  1. Strips meaningless `ui_wait` / `os_wait` / `ui_inspect` / `os_observe` no-op steps before/after real actions.
     *  2. Eliminates closed screen-state detour cycles (`H1 -> H2 -> ... -> H1 -> H3`): when two steps
     *     share the same non-empty `expectedHierarchyHash` separated by an intermediate state detour,
     *     prunes the redundant cycle `[i+1 .. j]` while preserving any parameter-carrying input step.
     *  3. Collapses duplicate identical consecutive actions.
     */
    fun compressTrajectoryDreamRsi(steps: List<SkillStep>): List<SkillStep> {
        if (steps.size <= 1) return steps

        // Pass 1: Strip redundant no-op wait/inspect/observe steps around real actions
        val hasRealAction = steps.any { !isNoopInspectOrWaitStep(it) }
        val noNoop = if (hasRealAction) {
            steps.filterNot { isNoopInspectOrWaitStep(it) }
        } else {
            val collapsed = ArrayList<SkillStep>(steps.size)
            for (step in steps) {
                val prev = collapsed.lastOrNull()
                if (prev == null || !prev.tool.equals(step.tool, ignoreCase = true) ||
                    canonicalArgsKey(prev.argsJson) != canonicalArgsKey(step.argsJson)
                ) {
                    collapsed += step
                }
            }
            collapsed
        }
        if (noNoop.size <= 1) return noNoop

        // Pass 2: Pre-state cycle / loop elimination over expectedHierarchyHash (preserve parameter-carrying input steps).
        // Because `expectedHierarchyHash` records the pre-state BEFORE executing each step, when `noNoop[i]`
        // and `noNoop[j]` (j > i + 1) share pre-state `h` across an intermediate detour, the detour was executing
        // `[i until j]` which looped back to `h` right before `noNoop[j]`. Prune `[i until j]` (preserving any
        // parameter-carrying input step) and keep `noNoop[j]` as the shortest exit transition from `h`!
        val acyclic = ArrayList<SkillStep>(noNoop.size)
        var i = 0
        while (i < noNoop.size) {
            val cur = noNoop[i]
            val h = cur.expectedHierarchyHash.trim()
            var cycleEnd = -1
            if (h.isNotEmpty()) {
                for (j in noNoop.lastIndex downTo i + 2) {
                    val hj = noNoop[j].expectedHierarchyHash.trim()
                    if (hj.equals(h, ignoreCase = true)) {
                        val hasIntermediateDetour = (i + 1 until j).any { k ->
                            !noNoop[k].expectedHierarchyHash.trim().equals(h, ignoreCase = true)
                        }
                        if (hasIntermediateDetour) {
                            cycleEnd = j
                            break
                        }
                    }
                }
            }
            if (cycleEnd > i + 1) {
                for (k in i until cycleEnd) {
                    if (isParameterCarryingInputStep(noNoop[k])) {
                        acyclic += noNoop[k]
                    }
                }
                acyclic += noNoop[cycleEnd]
                i = cycleEnd + 1
            } else {
                acyclic += cur
                i++
            }
        }

        // Pass 3: Collapse duplicate identical consecutive actions
        val deduped = ArrayList<SkillStep>(acyclic.size)
        for (step in acyclic) {
            val prev = deduped.lastOrNull()
            if (prev != null &&
                prev.tool.equals(step.tool, ignoreCase = true) &&
                canonicalArgsKey(prev.argsJson) == canonicalArgsKey(step.argsJson)
            ) {
                continue
            }
            deduped += step
        }
        return deduped
    }

    /**
     * **RRSI (`arXiv:2609.24972`) Anti-Overfitting Critic**:
     * Screens skill candidates for safety, trajectory compactness, semantic landmark grounding,
     * and complexity-penalized generalization quality before promotion into System-0.
     */
    fun criticAuditSkillCandidate(
        rawIntent: String,
        steps: List<SkillStep>,
    ): CriticVerdict {
        val pruned = compressTrajectoryDreamRsi(steps)
        if (pruned.isEmpty()) {
            return CriticVerdict(
                approved = false,
                score = 0f,
                reason = "RRSI_REJECT_EMPTY: 压缩后无有效执行步骤",
                prunedSteps = emptyList(),
            )
        }
        if (SENSITIVE_NO_COMPILE_REGEX.containsMatchIn(rawIntent) || containsPaymentOrSensitiveStep(rawIntent, pruned)) {
            return CriticVerdict(
                approved = false,
                score = 0f,
                reason = "RRSI_REJECT_SENSITIVE: 敏感/资金/付款流程禁止编译为免确认 System-0 技能",
                prunedSteps = pruned,
            )
        }
        if (pruned.size > MAX_CRITIC_STEPS) {
            val bloatedScore = (0.35f - 0.03f * (pruned.size - MAX_CRITIC_STEPS)).coerceIn(0f, 0.35f)
            return CriticVerdict(
                approved = false,
                score = bloatedScore,
                reason = "RRSI_REJECT_BLOATED: 轨迹过长(${pruned.size} > $MAX_CRITIC_STEPS)，易漂移且泛化差",
                prunedSteps = pruned,
            )
        }
        if (pruned.all { isNoopInspectOrWaitStep(it) }) {
            return CriticVerdict(
                approved = false,
                score = 0.15f,
                reason = "RRSI_REJECT_NOOP_ONLY: 仅包含等待/观察无状态推进步骤",
                prunedSteps = pruned,
            )
        }
        val allowCanvasCoords = JCC_CANVAS_ALLOW_REGEX.containsMatchIn(rawIntent)
        val semanticCount = pruned.count { hasSemanticLandmark(it) }
        if (semanticCount == 0 && !allowCanvasCoords) {
            return CriticVerdict(
                approved = false,
                score = 0.18f,
                reason = "RRSI_REJECT_BRITTLE_PIXEL_ONLY: 纯硬编码(x,y)像素路径缺乏语义/控件ID/拓扑/DSL地标",
                prunedSteps = pruned,
            )
        }

        val semanticRatio = if (semanticCount > 0) semanticCount.toFloat() / pruned.size else 0.65f
        val verificationBonus = if (pruned.any {
                it.expectedHierarchyHash.isNotBlank() ||
                    it.expectedActivity.isNotBlank() ||
                    it.targetResourceId.isNotBlank() ||
                    it.postContract.isNotBlank()
            }
        ) 0.06f else 0f
        val compressionBonus = if (pruned.size < steps.size) 0.04f else 0f
        val baseQuality = (0.55f + 0.35f * semanticRatio + verificationBonus + compressionBonus).coerceIn(0f, 1f)
        val rawPixelFraction = if (allowCanvasCoords) 0f else (pruned.size - semanticCount).toFloat() / pruned.size
        val complexityPenalty = ((pruned.size - 1).coerceAtLeast(0) * 0.025f + rawPixelFraction * 0.18f).coerceIn(0f, 0.55f)
        val score = (baseQuality - complexityPenalty).coerceIn(0f, 1f)
        if (score < MIN_CRITIC_SCORE) {
            return CriticVerdict(
                approved = false,
                score = score,
                reason = "RRSI_REJECT_LOW_GENERALIZATION: 复杂度正则评分过低(${"%.2f".format(Locale.US, score)} < $MIN_CRITIC_SCORE)",
                prunedSteps = pruned,
            )
        }
        return CriticVerdict(
            approved = true,
            score = score,
            reason = "RRSI_APPROVED: 语义稳健且路径精简(steps=${pruned.size}, score=${"%.2f".format(Locale.US, score)})",
            prunedSteps = pruned,
        )
    }

    private fun extractStepStringValues(argsJson: String): List<String> {
        val out = LinkedHashSet<String>()
        fun collectValue(raw: String) {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return
            out += trimmed
            if ('\n' in trimmed || ';' in trimmed || '；' in trimmed || '|' in trimmed || '｜' in trimmed) {
                trimmed.split('\n', ';', '；', '|', '｜').forEach { seg ->
                    val cleanSeg = seg.trim()
                    if (cleanSeg.isNotEmpty()) {
                        out += cleanSeg
                        val strippedDsl = cleanSeg.replace(Regex("""^(?:ct|wf|c|t|u)\s+""", RegexOption.IGNORE_CASE), "").trim()
                        if (strippedDsl.isNotEmpty()) out += strippedDsl
                    }
                }
            } else {
                val strippedDsl = trimmed.replace(Regex("""^(?:ct|wf|c|t|u)\s+""", RegexOption.IGNORE_CASE), "").trim()
                if (strippedDsl.isNotEmpty() && strippedDsl != trimmed) out += strippedDsl
            }
        }
        fun walk(el: JsonElement) {
            when (el) {
                is JsonPrimitive -> if (el.isString) {
                    el.contentOrNull?.let(::collectValue)
                }
                is JsonArray -> el.forEach(::walk)
                is JsonObject -> el.values.forEach(::walk)
            }
        }
        val parsed = runCatching { json.parseToJsonElement(argsJson) }.getOrNull()
        if (parsed != null) {
            walk(parsed)
        } else {
            Regex(""""([^"\\]*(?:\\.[^"\\]*)*)"""").findAll(argsJson).forEach { m ->
                collectValue(m.groupValues[1])
            }
        }
        return out.toList()
    }

    /**
     * Fail-closed Deny-First payment & sensitive-step check across BOTH intent and every step payload
     * (prevents compiling a checkout/payment button hidden under an innocuous intent title or JSON wrapper).
     */
    private fun containsPaymentOrSensitiveStep(rawIntent: String, steps: List<SkillStep>): Boolean {
        val strictPolicy = SolSensitiveGuard.SensitivePolicy.paymentOnly()
        val combinedSteps = steps.joinToString(" ") { "${it.tool} ${it.argsJson}" }
        if (SENSITIVE_NO_COMPILE_REGEX.containsMatchIn(combinedSteps)) return true
        for (st in steps) {
            val screenCtx = "$rawIntent ${st.expectedActivity}"
            val extractedValues = extractStepStringValues(st.argsJson)
            val candidates = (extractedValues + st.argsJson).distinct()
            for (cand in candidates) {
                if (SENSITIVE_NO_COMPILE_REGEX.containsMatchIn(cand)) return true
                val hit = SolSensitiveGuard.evaluateAction(
                    toolName = "ui_click",
                    actionText = cand,
                    screenText = screenCtx,
                    policy = strictPolicy,
                )
                if (hit != null && hit.category == SolSensitiveGuard.SensitiveCategory.PAYMENT) {
                    return true
                }
            }
        }
        return false
    }

    /** RRSI ROI metric: `successRate * ln(1 + hits) / (1 + 0.12 * steps.size)`. */
    fun computeSkillRoi(skill: CompiledSkill): Float {
        val successRate = if (skill.hits <= 0) 1f else (skill.successes.toFloat() / skill.hits.toFloat()).coerceIn(0f, 1f)
        val denom = 1f + 0.12f * skill.steps.size.coerceAtLeast(1)
        return (successRate * ln(1.0 + skill.hits.coerceAtLeast(0).toDouble()).toFloat()) / denom
    }

    /**
     * Automatically distills a verified multi-step trajectory into a parameterized deterministic
     * state-machine [CompiledSkill] inside System-0 (extracting variable arguments into `{slot_0}`,
     * `{slot_1}`, compressing via Dream-RSI, gating via RRSI Critic, and isolating by foldable [screenBucket]).
     */
    fun distillTrajectory(
        rawIntent: String,
        steps: List<SkillStep>,
        screenBucket: String = "",
        forcePromote: Boolean = false,
    ): CompiledSkill? = synchronized(lock) {
        if (steps.isEmpty()) return null
        val norm = normalizeIntent(rawIntent)
        if (norm.length < 2) return null
        // Fail-closed: NEVER allow forcePromote or normal compile to cache a payment/transfer workflow!
        if (SENSITIVE_NO_COMPILE_REGEX.containsMatchIn(rawIntent) || containsPaymentOrSensitiveStep(rawIntent, steps)) {
            return null
        }
        val cleanBucket = screenBucket.trim()

        val verdict = criticAuditSkillCandidate(rawIntent, steps)
        if (!forcePromote && !verdict.approved) return null
        val compressedSteps = verdict.prunedSteps.ifEmpty { if (forcePromote) steps else return null }
        val prunedDelta = (steps.size - compressedSteps.size).coerceAtLeast(0)

        val (template, slots, parameterizedSteps) = extractParameterizedTemplate(rawIntent.trim(), compressedSteps)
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
        val requiredHits = if (forcePromote || compressedSteps.all { it.tool in ONE_SHOT_SAFE_TOOLS }) 1 else COMPILE_THRESHOLD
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
            stepsPrunedCount = state.stepsPrunedCount + prunedDelta,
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
        // Fail-closed: NEVER allow hotUpdateSkill to compile or update a payment/transfer/sensitive workflow!
        if (SENSITIVE_NO_COMPILE_REGEX.containsMatchIn(rawIntent) || containsPaymentOrSensitiveStep(rawIntent, newSteps)) {
            return null
        }
        val compressedSteps = compressTrajectoryDreamRsi(newSteps).ifEmpty { newSteps }
        val prunedDelta = (newSteps.size - compressedSteps.size).coerceAtLeast(0)
        val existingEntry = state.skills.entries.firstOrNull { it.value.id == skillId }
        val cleanBucket = screenBucket.trim().ifEmpty { existingEntry?.value?.screenBucket.orEmpty() }
        val (template, slots, parameterizedSteps) = extractParameterizedTemplate(rawIntent.trim(), compressedSteps)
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
            skills = trimSkillsMap(state.skills + (key to updated)),
            stepsPrunedCount = state.stepsPrunedCount + prunedDelta,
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

    /** Read-only snapshot of bounded Dream-RSI discovery-tree transition edges (max 400). */
    fun discoveryEdgesSnapshot(): List<DiscoveryEdge> = synchronized(lock) {
        state.discoveryEdges.toList()
    }

    /** Read-only snapshot of persisted CRSI-SIM cross-model memory entries (max 120). */
    fun simMemoriesSnapshot(): List<SimMemoryEntry> = synchronized(lock) {
        state.simMemories.toList()
    }

    /**
     * Returns the RRSI-regularized + Dream-RSI-evolved harness policy genome for `(lane, modelFamily)`,
     * falling back cleanly to `lane:$lane` and then to a safe default [TimingGenome].
     */
    fun recommendHarnessPolicy(lane: String, modelFamily: String = ""): TimingGenome = synchronized(lock) {
        val cleanLane = lane.trim().ifEmpty { "default" }
        val baseSig = "lane:$cleanLane"
        if (modelFamily.isNotBlank()) {
            val fam = normalizeModelFamily(modelFamily)
            val modelSig = "$baseSig:model:$fam"
            state.genomes[modelSig]?.let { return@synchronized it }
        }
        state.genomes[baseSig] ?: TimingGenome(signature = baseSig)
    }

    /**
     * **SIM & CRSI (Nov 2026)** — Records or refines a cross-model Self-Improvement Memory lesson.
     * - Groups by `(problemCluster, normalizedStrategy)` to prevent duplicate memory bloat.
     * - Adds confirming model families to `verifiedModelFamilies` for cross-model transfer.
     * - Automatically quarantines (`quarantined = true`) when `regressions >= 2 && regressions >= successes`.
     */
    fun recordSimLesson(
        problemCluster: String,
        rootCause: String,
        strategy: String,
        prePrediction: String,
        observedOutcome: String,
        modelFamily: String,
        success: Boolean,
        stepSavings: Int = 0,
    ): SimMemoryEntry = synchronized(lock) {
        val entry = recordSimLessonLocked(
            problemCluster = problemCluster,
            rootCause = rootCause,
            strategy = strategy,
            prePrediction = prePrediction,
            observedOutcome = observedOutcome,
            modelFamily = modelFamily,
            success = success,
            stepSavings = stepSavings,
        )
        persistLocked()
        _snapshot.value = buildSnapshot(state)
        entry
    }

    /**
     * Retrieves non-quarantined CRSI-SIM lessons matching [currentPkg] or [intent] archetype,
     * prioritizing cross-model-verified entries (`verifiedModelFamilies.size > 1`) and high [SimMemoryEntry.stepSavings].
     */
    fun retrieveCrossModelSimLessons(
        intent: String,
        currentPkg: String,
        targetModelFamily: String = "",
        limit: Int = 3,
    ): List<SimMemoryEntry> = synchronized(lock) {
        val memories = state.simMemories
        if (memories.isEmpty()) return@synchronized emptyList()

        val pkgLow = currentPkg.trim().lowercase()
        val intentLow = intent.trim().lowercase()
        val intentNorm = normalizeIntent(intent)
        val targetFam = if (targetModelFamily.isNotBlank()) normalizeModelFamily(targetModelFamily) else ""
        val appSkill = SolUniversalRsiSkillAtlas.matchAppSkill(intent, currentPkg)
        val behaviors = SolUniversalRsiSkillAtlas.matchUniversalBehaviors(intent, topK = 2)

        memories
            .asSequence()
            .filter { !it.quarantined && it.successes > 0 }
            .mapNotNull { entry ->
                val clusterLow = entry.problemCluster.trim().lowercase()
                var relevance = 0f
                if (pkgLow.isNotEmpty() && (clusterLow.startsWith("$pkgLow:") || clusterLow == pkgLow || pkgLow in clusterLow)) {
                    relevance += 4.0f
                }
                if (appSkill != null) {
                    if (appSkill.packages.any { it.lowercase() in clusterLow } || appSkill.id.lowercase() in clusterLow) {
                        relevance += 3.0f
                    }
                }
                for (b in behaviors) {
                    val bId = b.id.lowercase()
                    val bShort = bId.removePrefix("rsi_")
                    if (bId in clusterLow || (bShort.length >= 4 && bShort in clusterLow)) {
                        relevance += 3.0f
                    }
                }
                if (intentNorm.isNotEmpty()) {
                    val entryTextNorm = normalizeIntent("${entry.problemCluster} ${entry.rootCause} ${entry.strategy}")
                    val sim = intentSimilarity(intentNorm, entryTextNorm)
                    if (sim >= 0.16f) {
                        relevance += sim * 4.0f
                    }
                }
                val clusterTokens = clusterLow.split(':', '_', '-', ' ', '.').filter { it.length >= 2 }
                var tokenHits = 0
                for (tok in clusterTokens) {
                    if ((intentLow.isNotEmpty() && tok in intentLow) || (pkgLow.isNotEmpty() && tok in pkgLow)) {
                        tokenHits++
                    }
                }
                relevance += (tokenHits * 1.2f).coerceAtMost(3.0f)

                if (relevance <= 0f) return@mapNotNull null

                val crossModelBoost = if (entry.verifiedModelFamilies.size > 1) {
                    2.6f + 0.65f * (entry.verifiedModelFamilies.size - 1)
                } else {
                    0f
                }
                val teacherBoost = if (entry.sourceModelFamily in STRONG_TEACHER_FAMILIES) 0.8f else 0f
                val targetBoost = if (targetFam.isNotEmpty() && targetFam in entry.verifiedModelFamilies) 0.5f else 0f
                val savingsBoost = entry.stepSavings.coerceIn(0, 8) * 0.45f
                val reliability = entry.successes.toFloat() / (entry.successes + entry.regressions).coerceAtLeast(1).toFloat()
                val totalScore = (relevance + crossModelBoost + teacherBoost + targetBoost + savingsBoost) * (0.5f + 0.5f * reliability)
                entry to totalScore
            }
            .sortedWith(compareByDescending<Pair<SimMemoryEntry, Float>> { it.second }.thenByDescending { it.first.updatedAtMs })
            .take(limit.coerceIn(1, 10))
            .map { it.first }
            .toList()
    }

    /** Formats ultra-concise, zero-bloat CRSI-SIM cross-model guidance strictly within [maxChars]. */
    fun formatSimGuidanceBlock(
        intent: String,
        currentPkg: String,
        targetModelFamily: String = "",
        maxChars: Int = 360,
    ): String {
        if (maxChars <= 16) return ""
        val lessons = retrieveCrossModelSimLessons(intent, currentPkg, targetModelFamily, limit = 3)
        if (lessons.isEmpty()) return ""
        val header = "[CRSI-SIM 跨模型自进化记忆]"
        return buildString {
            append(header)
            for (entry in lessons) {
                val modelsTag = if (entry.verifiedModelFamilies.size > 1) {
                    "${entry.verifiedModelFamilies.size}模型验证"
                } else {
                    entry.sourceModelFamily
                }
                val saveTag = if (entry.stepSavings > 0) "省${entry.stepSavings}步" else ""
                val meta = listOf(modelsTag, saveTag).filter { it.isNotEmpty() }.joinToString("·")
                val causeSuffix = if (entry.rootCause.isNotBlank()) "（避坑:${entry.rootCause.take(24)}）" else ""
                val line = "\n• [$meta] ${entry.strategy.take(72)}$causeSuffix"
                if (length + line.length <= maxChars) {
                    append(line)
                } else if (length == header.length) {
                    val remain = (maxChars - length).coerceAtLeast(0)
                    if (remain > 4) append(line.take(remain))
                    break
                } else {
                    break
                }
            }
        }.trim().take(maxChars)
    }

    private fun recordSimLessonLocked(
        problemCluster: String,
        rootCause: String,
        strategy: String,
        prePrediction: String,
        observedOutcome: String,
        modelFamily: String,
        success: Boolean,
        stepSavings: Int = 0,
    ): SimMemoryEntry {
        val now = System.currentTimeMillis()
        val cluster = problemCluster.trim().lowercase().ifBlank { "general" }.take(80)
        val fam = normalizeModelFamily(modelFamily)
        val cleanStrategy = strategy.trim().take(160)
        val stratNorm = normalizeIntent(cleanStrategy).ifBlank { cleanStrategy.lowercase() }.take(72)
        val list = state.simMemories.toMutableList()

        val existingIdx = list.indexOfFirst { entry ->
            if (!entry.problemCluster.equals(cluster, ignoreCase = true)) return@indexOfFirst false
            val existingNorm = normalizeIntent(entry.strategy).ifBlank { entry.strategy.lowercase() }.take(72)
            existingNorm == stratNorm || (existingNorm.length >= 4 && stratNorm.length >= 4 && intentSimilarity(existingNorm, stratNorm) >= 0.78f)
        }

        val resultEntry = if (existingIdx >= 0) {
            val prev = list[existingIdx]
            val nextSuccesses = prev.successes + if (success) 1 else 0
            val nextRegressions = prev.regressions + if (!success) 1 else 0
            val nextVerified = if (success) {
                val base = if (prev.verifiedModelFamilies.isEmpty() && prev.successes > 0) {
                    listOf(prev.sourceModelFamily)
                } else {
                    prev.verifiedModelFamilies
                }
                (base + fam).distinct()
            } else {
                prev.verifiedModelFamilies
            }
            val nextQuarantined = nextRegressions >= 2 && nextRegressions >= nextSuccesses
            val updated = prev.copy(
                rootCause = rootCause.trim().ifBlank { prev.rootCause }.take(120),
                prePrediction = prePrediction.trim().ifBlank { prev.prePrediction }.take(120),
                observedOutcome = observedOutcome.trim().ifBlank { prev.observedOutcome }.take(120),
                verifiedModelFamilies = nextVerified,
                successes = nextSuccesses,
                regressions = nextRegressions,
                stepSavings = if (success) maxOf(prev.stepSavings, stepSavings.coerceAtLeast(0)) else prev.stepSavings,
                updatedAtMs = now,
                quarantined = nextQuarantined,
            )
            list[existingIdx] = updated
            updated
        } else {
            val created = SimMemoryEntry(
                id = "sim-${(cluster + "|" + stratNorm).hashCode().toUInt().toString(16)}",
                problemCluster = cluster,
                rootCause = rootCause.trim().take(120),
                strategy = cleanStrategy,
                prePrediction = prePrediction.trim().take(120),
                observedOutcome = observedOutcome.trim().take(120),
                sourceModelFamily = fam,
                verifiedModelFamilies = if (success) listOf(fam) else emptyList(),
                successes = if (success) 1 else 0,
                regressions = if (success) 0 else 1,
                stepSavings = if (success) stepSavings.coerceAtLeast(0) else 0,
                updatedAtMs = now,
                quarantined = false,
            )
            list += created
            created
        }

        val bounded = if (list.size <= MAX_SIM_MEMORIES) {
            list
        } else {
            list.sortedWith(
                compareBy<SimMemoryEntry> { it.quarantined }
                    .thenByDescending { it.successes * (1 + it.verifiedModelFamilies.size) + it.stepSavings }
                    .thenByDescending { it.updatedAtMs },
            ).take(MAX_SIM_MEMORIES)
        }
        state = state.copy(simMemories = bounded)
        return resultEntry
    }

    private fun extractDiscoveryEdges(
        steps: List<SkillStep>,
        normIntent: String,
        totalLatencyMs: Long,
        success: Boolean,
    ): List<DiscoveryEdge> {
        if (steps.isEmpty()) return emptyList()
        val perStepMs = (totalLatencyMs / steps.size.coerceAtLeast(1)).coerceAtLeast(1L)
        return steps.mapIndexed { idx, step ->
            val fromHash = step.expectedHierarchyHash.trim()
                .ifEmpty { step.expectedActivity.trim() }
                .ifEmpty { if (idx == 0) "root:$normIntent" else "step_${idx - 1}" }
            val nextStep = steps.getOrNull(idx + 1)
            val toHash = nextStep?.expectedHierarchyHash?.trim()
                ?.ifEmpty { nextStep.expectedActivity.trim() }
                .orEmpty()
                .ifEmpty {
                    if (idx == steps.lastIndex) {
                        if (success) "goal:$normIntent" else "fail:$normIntent"
                    } else {
                        "step_$idx"
                    }
                }
            DiscoveryEdge(
                fromHash = fromHash,
                tool = step.tool,
                argsFingerprint = canonicalArgsKey(step.argsJson).take(48),
                toHash = toHash,
                latencyMs = perStepMs,
                success = success,
                stepIndex = idx,
            )
        }
    }

    /** Record a completed episode, compress trajectories via Dream-RSI, gate via RRSI Critic, auto-extract SIM lessons, and evolve. */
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
        val compressedSteps = compressTrajectoryDreamRsi(steps)
        val prunedDelta = (steps.size - compressedSteps.size).coerceAtLeast(0)
        val speedScore = (1f - (latencyMs / 3500f).coerceIn(0f, 1f))
        val reward = ((if (success) 0.65f else 0.10f) + 0.35f * speedScore).coerceIn(0f, 1f)
        val lesson = buildString {
            append(if (usedSystem0Skill) "System-0极速技能" else "$lane/$routedModel")
            append(" · ${latencyMs}ms · ")
            append(if (success) "成功" else "需重试")
            if (compressedSteps.isNotEmpty()) append(" (${compressedSteps.size}步)")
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
            steps = compressedSteps,
            lesson = lesson,
        )

        val nextSkills = state.skills.toMutableMap()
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
        val newEdges = extractDiscoveryEdges(steps, norm, latencyMs.coerceAtLeast(1L), success)
        val nextEdges = (state.discoveryEdges + newEdges).takeLast(MAX_DISCOVERY_EDGES)

        // Level-2 Workflow-to-Skill Compiler + Dream-RSI Compression + RRSI Critic Anti-Overfitting Gate:
        //  - Never auto-compile destructive/financial/payment workflows into blind 0-LLM System-0 replays!
        //  - Reject bloated (>14 steps) or brittle raw-pixel-only trajectories via RRSI Critic
        //  - 1-shot promote deterministic OS semantic / batch workflows for instant second-run speedup
        //  - 2-shot promote general UI workflows (or parameterized templates) once proven consistent
        if (success && !usedSystem0Skill && compressedSteps.isNotEmpty() && norm.length >= 2) {
            val verdict = criticAuditSkillCandidate(rawIntent, steps)
            if (verdict.approved) {
                val vettedSteps = verdict.prunedSteps
                val cleanBucket = screenBucket.trim()
                val (template, slots, paramSteps) = extractParameterizedTemplate(rawIntent.trim(), vettedSteps)
                val keyBase = if (slots.isNotEmpty()) {
                    normalizeIntent(template.replace(SLOT_PLACEHOLDER_REGEX, " _slot_ "))
                } else {
                    norm
                }
                val storageKey = if (cleanBucket.isNotEmpty()) "$cleanBucket::$keyBase" else keyBase
                if (storageKey !in nextSkills && norm !in nextSkills) {
                    val requiredHits = if (vettedSteps.all { it.tool in ONE_SHOT_SAFE_TOOLS }) 1 else COMPILE_THRESHOLD
                    val matching = nextEpisodes.filter { prior ->
                        prior.success && (
                            (prior.normalizedIntent == norm && compressTrajectoryDreamRsi(prior.steps) == vettedSteps) ||
                                (slots.isNotEmpty() && extractTemplateBindings(prior.rawIntent, template, slots) != null)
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
        }

        // Update timing genome sample stats (lane-level + model-family-level)
        val sig = "lane:$lane"
        val prevG = state.genomes[sig] ?: TimingGenome(signature = sig)
        val n = prevG.samples + 1
        val nextG = prevG.copy(
            samples = n,
            fitness = ((prevG.fitness * prevG.samples) + reward) / n.toFloat(),
        )
        val updatedGenomes = state.genomes.toMutableMap()
        updatedGenomes[sig] = nextG

        val modelLow = routedModel.trim().lowercase()
        val modelFam = normalizeModelFamily(routedModel)
        if (modelLow.isNotEmpty() && modelLow !in INTERNAL_SYNTHETIC_MODELS && modelFam != "unknown") {
            val modelSig = "$sig:model:$modelFam"
            val prevMg = state.genomes[modelSig] ?: TimingGenome(signature = modelSig)
            val mn = prevMg.samples + 1
            updatedGenomes[modelSig] = prevMg.copy(
                samples = mn,
                fitness = ((prevMg.fitness * prevMg.samples) + reward) / mn.toFloat(),
            )
        }

        state = state.copy(
            generation = nextGen,
            promotions = nextPromos,
            tokensSavedEstimate = nextSaved,
            skills = trimSkillsMap(nextSkills),
            genomes = updatedGenomes,
            episodes = nextEpisodes,
            discoveryEdges = nextEdges,
            stepsPrunedCount = state.stepsPrunedCount + prunedDelta,
        )

        // Auto-extract concise CRSI-SIM lesson on minimal-step success or recoverable failure
        if (!usedSystem0Skill && compressedSteps.isNotEmpty() && norm.length >= 2 &&
            modelLow !in INTERNAL_SYNTHETIC_MODELS &&
            !SENSITIVE_NO_COMPILE_REGEX.containsMatchIn(rawIntent)
        ) {
            val appPkg = SolUniversalRsiSkillAtlas.matchAppSkill(rawIntent)?.packages?.firstOrNull() ?: lane
            val behaviorId = SolUniversalRsiSkillAtlas.matchUniversalBehaviors(rawIntent, topK = 1).firstOrNull()?.id ?: "general"
            val cluster = "$appPkg:$behaviorId"
            val toolChain = compressedSteps.take(4).joinToString("→") { it.tool }
            val strategyStr = "${norm.take(26)} 优先走 $toolChain"
            if (success && compressedSteps.size <= 5) {
                val savings = prunedDelta.coerceAtLeast(if (compressedSteps.size <= 3) 1 else 0)
                recordSimLessonLocked(
                    problemCluster = cluster,
                    rootCause = if (prunedDelta > 0) "消除${prunedDelta}个冗余/环路步骤" else "高效最短路径直达",
                    strategy = strategyStr,
                    prePrediction = "预计${compressedSteps.size}步直达",
                    observedOutcome = "成功(${latencyMs}ms,${compressedSteps.size}步)",
                    modelFamily = modelFam,
                    success = true,
                    stepSavings = savings,
                )
            } else if (!success) {
                recordSimLessonLocked(
                    problemCluster = cluster,
                    rootCause = "步骤${compressedSteps.last().tool}执行未达预期",
                    strategy = strategyStr,
                    prePrediction = "需切换语义地标或清理遮挡弹窗",
                    observedOutcome = "失败(${latencyMs}ms,${compressedSteps.size}步)",
                    modelFamily = modelFam,
                    success = false,
                    stepSavings = 0,
                )
            }
        }

        if (n % 3 == 0) {
            evolveDreamRsiLocked()
        }
        persistLocked()
        _snapshot.value = buildSnapshot(state)
        return newlyCompiled
    }

    /** Dream-RSI Off-Policy Replay Sweep + RRSI Annealed Mutation + Pruner + AlphaEvolve Non-Regression Gate. */
    fun evolveDreamRsi(): Int = synchronized(lock) {
        val promoted = evolveDreamRsiLocked()
        persistLocked()
        _snapshot.value = buildSnapshot(state)
        promoted
    }

    private fun evolveDreamRsiLocked(): Int {
        var promoted = 0
        var replaysExecuted = 0
        var nextGen = state.generation
        var nextPromos = state.promotions
        val nextGenomes = state.genomes.toMutableMap()

        // Build per-tool edge reliability table from Dream-RSI discovery-tree edges (zero live/LLM cost)
        val edgeTotals = HashMap<String, Int>()
        val edgeWins = HashMap<String, Int>()
        for (edge in state.discoveryEdges) {
            val key = edge.tool.lowercase()
            edgeTotals[key] = (edgeTotals[key] ?: 0) + 1
            if (edge.success) edgeWins[key] = (edgeWins[key] ?: 0) + 1
        }
        val edgeFailRates = HashMap<String, Float>(edgeTotals.size)
        for ((tool, total) in edgeTotals) {
            val ok = edgeWins[tool] ?: 0
            edgeFailRates[tool] = ((total - ok).toFloat() / total.coerceAtLeast(1).toFloat()).coerceIn(0f, 1f)
        }

        for ((sig, incumbent) in state.genomes) {
            val trace = resolveGenomeTrace(sig)
            if (trace.size < 3) continue
            replaysExecuted++

            val clusters = trace.groupBy { it.normalizedIntent.ifBlank { it.lane } }
            val incFit = evaluateGenomeReplay(incumbent, trace, edgeFailRates)
            val incClusterRates = simulateClusterSuccessRates(incumbent, clusters, edgeFailRates)

            val failRate = trace.count { !it.success }.toFloat() / trace.size
            val avgLat = trace.map { it.latencyMs }.average().toFloat()
            val avgSteps = trace.map { it.steps.size.coerceAtLeast(1) }.average().toFloat()
            val avgEdgeFail = trace.flatMap { it.steps }
                .mapNotNull { edgeFailRates[it.tool.lowercase()] }
                .takeIf { it.isNotEmpty() }
                ?.average()?.toFloat() ?: failRate

            // RRSI Temporally Annealed Mutation Budget: anneal = 1 / (1 + 0.25 * (gen - 1))
            val anneal = 1f / (1f + 0.25f * (incumbent.generation - 1).coerceAtLeast(0))
            val targetLead = (avgLat * 0.035f).coerceIn(14f, 90f)
            val stable = failRate < 0.12f && avgEdgeFail < 0.15f
            val targetSettle = if (stable) 100L else 210L
            val targetBatch = when {
                !stable -> 1
                avgSteps >= 3.0f -> 4
                avgSteps >= 1.8f -> 3
                else -> 2
            }

            fun lerpLead(goal: Float, gain: Float): Float =
                (incumbent.leadMs + (goal - incumbent.leadMs) * (gain * anneal)).coerceIn(12f, 90f)

            fun lerpSettle(goal: Long, gain: Float): Long =
                (incumbent.stepSettleMs + ((goal - incumbent.stepSettleMs) * (gain * anneal)).toLong()).coerceIn(85L, 260L)

            val cands = listOf(
                incumbent.copy(
                    leadMs = lerpLead(targetLead, 0.70f),
                    stepSettleMs = lerpSettle(targetSettle, 0.70f),
                    maxBatchActions = targetBatch,
                    skipRedundantInspect = stable,
                ),
                incumbent.copy(
                    leadMs = lerpLead((targetLead * 0.90f).coerceIn(12f, 90f), 0.90f),
                    stepSettleMs = lerpSettle(92L, 0.85f),
                    maxBatchActions = (incumbent.maxBatchActions + 1).coerceIn(1, 4),
                    skipRedundantInspect = true,
                ),
                incumbent.copy(
                    leadMs = lerpLead((targetLead * 1.10f).coerceIn(14f, 90f), 0.65f),
                    stepSettleMs = lerpSettle(215L, 0.80f),
                    maxBatchActions = (incumbent.maxBatchActions - 1).coerceIn(1, 4),
                    skipRedundantInspect = false,
                ),
                incumbent.copy(
                    leadMs = lerpLead(targetLead, 0.45f),
                    stepSettleMs = lerpSettle(if (failRate < 0.20f) 130L else 195L, 0.50f),
                    maxBatchActions = targetBatch.coerceAtMost(2),
                    skipRedundantInspect = !incumbent.skipRedundantInspect,
                ),
            )

            var best = incumbent
            var bestFit = incFit
            for (cand in cands) {
                val candClusterRates = simulateClusterSuccessRates(cand, clusters, edgeFailRates)
                // Strict AlphaEvolve non-regression gate across EVERY recent episode cluster
                val regressesAnyCluster = incClusterRates.any { (clusterKey, incRate) ->
                    val candRate = candClusterRates[clusterKey] ?: 0f
                    candRate < incRate - 0.005f
                }
                if (regressesAnyCluster) continue

                val sc = evaluateGenomeReplay(cand, trace, edgeFailRates)
                if (sc > bestFit) {
                    bestFit = sc
                    best = cand
                }
            }
            if (best !== incumbent && bestFit >= incFit + MIN_EVOLVE_GAIN) {
                val newGenomeGen = incumbent.generation + 1
                val nextAnneal = 1f / (1f + 0.25f * (newGenomeGen - 1).coerceAtLeast(0))
                nextGenomes[sig] = best.copy(
                    generation = newGenomeGen,
                    fitness = bestFit,
                    annealStepScale = nextAnneal,
                )
                nextGen++
                nextPromos++
                promoted++
            }
        }

        val nextSkills = state.skills.toMutableMap()
        pruneLowRoiSkillsLocked(nextSkills, System.currentTimeMillis())

        val replayDelta = replaysExecuted.coerceAtLeast(
            if (state.episodes.isNotEmpty() || state.discoveryEdges.isNotEmpty()) 1 else 0,
        )
        state = state.copy(
            generation = nextGen,
            promotions = nextPromos,
            genomes = nextGenomes,
            skills = nextSkills,
            dreamReplaysRun = state.dreamReplaysRun + replayDelta,
        )
        return promoted
    }

    private fun resolveGenomeTrace(sig: String): List<RsiEpisode> {
        val raw = sig.removePrefix("lane:")
        val modelMarker = ":model:"
        val idx = raw.indexOf(modelMarker)
        return if (idx >= 0) {
            val lane = raw.substring(0, idx)
            val fam = raw.substring(idx + modelMarker.length)
            state.episodes.filter { it.lane == lane && normalizeModelFamily(it.routedModel) == fam }.takeLast(32)
        } else {
            state.episodes.filter { it.lane == raw }.takeLast(32)
        }
    }

    private fun simulateEpisodeSuccessProb(
        g: TimingGenome,
        ep: RsiEpisode,
        edgeFailRates: Map<String, Float>,
    ): Float {
        val epEdgeFail = ep.steps.mapNotNull { edgeFailRates[it.tool.lowercase()] }
            .takeIf { it.isNotEmpty() }
            ?.average()?.toFloat() ?: if (ep.success) 0f else 0.5f
        val flaky = !ep.success || epEdgeFail > 0.20f
        var prob = if (ep.success) 0.96f else 0.45f
        if (flaky) {
            if (g.stepSettleMs < 150L) {
                prob -= ((150L - g.stepSettleMs) / 100f) * 0.24f
            } else if (g.stepSettleMs >= 180L) {
                prob += ((g.stepSettleMs - 170L).coerceAtMost(80L) / 80f) * 0.12f
            }
            if (g.maxBatchActions > 2) {
                prob -= (g.maxBatchActions - 2) * 0.08f
            }
            prob += if (g.skipRedundantInspect) -0.07f else 0.05f
        } else {
            if (g.stepSettleMs < 85L) prob -= 0.05f
        }
        return prob.coerceIn(0f, 1f)
    }

    private fun simulateClusterSuccessRates(
        g: TimingGenome,
        clusters: Map<String, List<RsiEpisode>>,
        edgeFailRates: Map<String, Float>,
    ): Map<String, Float> {
        val out = LinkedHashMap<String, Float>(clusters.size)
        for ((k, eps) in clusters) {
            if (eps.isEmpty()) continue
            var sum = 0f
            for (ep in eps) {
                sum += simulateEpisodeSuccessProb(g, ep, edgeFailRates)
            }
            out[k] = sum / eps.size.toFloat()
        }
        return out
    }

    private fun evaluateGenomeReplay(
        g: TimingGenome,
        trace: List<RsiEpisode>,
        edgeFailRates: Map<String, Float>,
    ): Float {
        var sum = 0f
        for (ep in trace) {
            val epEdgeFail = ep.steps.mapNotNull { edgeFailRates[it.tool.lowercase()] }
                .takeIf { it.isNotEmpty() }
                ?.average()?.toFloat() ?: if (ep.success) 0f else 0.5f
            val flaky = !ep.success || epEdgeFail > 0.20f

            val idealLead = (ep.latencyMs * 0.035f).coerceIn(14f, 90f)
            val leadAlign = (1f - (abs(g.leadMs - idealLead) / 70f).coerceIn(0f, 1f)) * 0.22f
            val settleBonus = if (!flaky) {
                (1f - ((g.stepSettleMs - 90L).coerceAtLeast(0L) / 150f).coerceIn(0f, 1f)) * 0.16f
            } else {
                if (g.stepSettleMs >= 180L) 0.14f else if (g.stepSettleMs < 140L) -0.08f else 0.04f
            }
            val batchBonus = if (!flaky && ep.steps.size >= 2) {
                (minOf(g.maxBatchActions, ep.steps.size.coerceAtMost(4)) / 4f) * 0.10f
            } else if (flaky && g.maxBatchActions > 2) {
                -0.06f
            } else {
                0.03f
            }
            val inspectBonus = if (!flaky) {
                if (g.skipRedundantInspect) 0.04f else 0.01f
            } else {
                if (!g.skipRedundantInspect) 0.05f else -0.04f
            }
            sum += (ep.reward * 0.48f + leadAlign + settleBonus + batchBonus + inspectBonus).coerceIn(0f, 1f)
        }
        return (sum / trace.size).coerceIn(0f, 1f)
    }

    /**
     * **RRSI Pruner**: scores skills by `ROI = successRate * ln(1 + hits) / (1 + 0.12 * steps.size)`
     * and prunes stagnant failing or bloated low-ROI skills while strictly protecting seed skills with
     * 0 failures and freshly compiled skills within their grace window.
     */
    private fun pruneLowRoiSkillsLocked(
        skills: MutableMap<String, CompiledSkill>,
        nowMs: Long,
    ): Int {
        if (skills.isEmpty()) return 0
        val toRemove = ArrayList<String>()
        for ((key, skill) in skills) {
            // Protect seed skills with 0 failures & unused/zero-failure skills
            if (skill.hits == 0 && skill.consecutiveFailures == 0) continue
            if (skill.id.startsWith("jcc_") && skill.consecutiveFailures == 0 && skill.successes >= skill.hits) continue

            val successRate = if (skill.hits <= 0) 1f else (skill.successes.toFloat() / skill.hits.toFloat()).coerceIn(0f, 1f)
            val roi = computeSkillRoi(skill)
            val withinGrace = skill.compiledAtMs > 0L && (nowMs - skill.compiledAtMs) < SKILL_PRUNE_GRACE_MS

            val stagnantFailing = (skill.consecutiveFailures >= 2) ||
                (skill.hits >= 2 && skill.successes == 0) ||
                (skill.hits >= 3 && successRate < 0.40f)
            val bloatedLowRoi = skill.steps.size > 10 && skill.hits >= 3 && successRate < 0.75f && roi < 0.35f
            val agedLowRoi = !withinGrace && skill.hits >= 4 && successRate < 0.65f && roi < 0.25f

            if (stagnantFailing || bloatedLowRoi || agedLowRoi) {
                toRemove += key
            }
        }
        for (k in toRemove) {
            skills.remove(k)
        }
        return toRemove.size
    }

    private fun trimSkillsMap(skills: Map<String, CompiledSkill>): Map<String, CompiledSkill> {
        if (skills.size <= MAX_SKILLS) return skills
        val keep = skills.entries
            .sortedWith(
                compareByDescending<Map.Entry<String, CompiledSkill>> { computeSkillRoi(it.value) }
                    .thenByDescending { it.value.successes }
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
            stepsPrunedCount = s.stepsPrunedCount,
            dreamReplaysRun = s.dreamReplaysRun,
            simMemoryCount = s.simMemories.count { !it.quarantined && it.successes > 0 },
        )
    }
}
