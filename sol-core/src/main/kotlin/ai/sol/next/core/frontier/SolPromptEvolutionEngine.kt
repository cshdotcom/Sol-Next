/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
 */

package ai.sol.next.core.frontier

import ai.sol.next.core.net.SolMeshClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Google DeepMind AlphaEvolve / Promptbreeder-inspired Self-Evolving Prompt & Goal Optimizer.
 *
 * Evolves a vague 1-sentence human wish into a razor-sharp, sub-goal-complete executive contract
 * (with explicit target platforms, metrics, verification criteria, and output format) so the
 * autonomous OS agent completes complex workflows in a single thorough run.
 */
object SolPromptEvolutionEngine {

    data class EvolvedPrompt(
        val original: String,
        val evolved: String,
        val improvements: List<String>,
        val usedLlm: Boolean,
    )

    suspend fun evolveGoal(
        mesh: SolMeshClient?,
        rawGoal: String,
        modelAlias: String = SolMeshClient.DEFAULT_MODEL,
    ): EvolvedPrompt = withContext(Dispatchers.IO) {
        val clean = rawGoal.trim()
        if (clean.isEmpty()) return@withContext EvolvedPrompt("", "", emptyList(), false)

        val llmOut = if (mesh != null) {
            try {
                withTimeoutOrNull(20_000L) {
                    mesh.chatDirect(
                        modelAlias = modelAlias,
                        messages = listOf(
                            SolMeshClient.ChatMessage(
                                "system",
                                "你是 AlphaEvolve 目标指令进化引擎。请把用户的简短口语需求进化为一条清晰、可直接交由手机智能体彻底执行的高质量指令：明确要打开的 App/平台、筛选维度、关键数据核验点与最终报告输出格式（只输出进化后的完整指令文本，控制在 140 字内，不要加前缀解释）。",
                            ),
                            SolMeshClient.ChatMessage("user", clean),
                        ),
                        maxTokens = 260,
                        reasoningEffort = "low",
                    ).text.trim()
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                null
            }?.takeIf { it.length >= clean.length }
        } else null

        if (!llmOut.isNullOrBlank()) {
            return@withContext EvolvedPrompt(
                original = clean,
                evolved = llmOut,
                improvements = listOf("明确平台与步骤", "补全对比与核验维度", "结构化报告交付"),
                usedLlm = true,
            )
        }

        // Deterministic instant offline evolution fallback (< 1ms)
        val offline = buildString {
            append(clean)
            if (!clean.contains("对比") && !clean.contains("汇总") && !clean.contains("报告")) {
                append("，完整核对所有关键明细与价格/数据后，整理成结构清晰、带重点结论与下一步建议的完整报告")
            }
            if (!clean.contains("核验") && !clean.contains("彻底")) {
                append("（确保全部子步骤彻底完成并逐项核验）")
            }
        }
        EvolvedPrompt(
            original = clean,
            evolved = offline,
            improvements = listOf("补全闭环核验要求", "要求结构化报告交付"),
            usedLlm = false,
        )
    }
}
