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
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Multi-Agent Swarm Council (DeepMind Society-of-Mind / Mixture-of-Agents Parallel Debate).
 *
 * Fans out a complex goal to 3 distinct specialist agents concurrently (`Strategist`, `Deep Analyst`,
 * `Hacker/Innovator`), then feeds all 3 perspectives into a `Chief Synthesizer` that resolves conflicts
 * and produces a comprehensive, publication-grade final deliverable.
 */
class SolAgentSwarmEngine(
    private val mesh: SolMeshClient,
) {
    data class SpecialistOutput(
        val role: String,
        val badge: String,
        val content: String,
        val elapsedMs: Long,
    )

    data class SwarmResult(
        val topic: String,
        val specialists: List<SpecialistOutput>,
        val finalSynthesis: String,
        val totalMs: Long,
    )

    private data class AgentRoleSpec(
        val role: String,
        val badge: String,
        val systemPrompt: String,
    )

    private val roles = listOf(
        AgentRoleSpec(
            role = "战略架构师",
            badge = "Architect",
            systemPrompt = "你是蜂群专家组中的【战略架构师】。请从全局视角把用户目标拆解为最优路线图、里程碑、资源分配与风险边界，直接输出精炼结构化要点（350字内）。",
        ),
        AgentRoleSpec(
            role = "深度研判官",
            badge = "Analyst",
            systemPrompt = "你是蜂群专家组中的【深度研判官】。请用严谨数据思维、量化对比、反例验证与隐藏陷阱排查，指出关键决策指标与最优选择依据（350字内）。",
        ),
        AgentRoleSpec(
            role = "极客突破手",
            badge = "Innovator",
            systemPrompt = "你是蜂群专家组中的【极客突破手】。请提供反常识的高杠杆捷径、自动化方案、前沿工具组合与效率倍增技巧，拒绝平庸建议（350字内）。",
        ),
    )

    suspend fun runCouncil(
        topic: String,
        contextHint: String = "",
        modelAlias: String = SolMeshClient.DEFAULT_MODEL,
        onProgress: (String) -> Unit = {},
    ): SwarmResult = withContext(Dispatchers.IO) {
        val t0 = System.nanoTime()
        val cleanTopic = topic.trim()
        if (cleanTopic.isEmpty()) {
            return@withContext SwarmResult("", emptyList(), "请输入需要推演的主题。", 1L)
        }
        onProgress("🐝 启动 4-Agent 多智能体蜂群并发推演（架构师 · 研判官 · 极客手）…")

        val specialistOutputs = coroutineScope {
            roles.map { spec ->
                async {
                    val s0 = System.nanoTime()
                    val userPrompt = buildString {
                        append("目标任务：").append(cleanTopic)
                        if (contextHint.isNotBlank()) append("\n补充背景：").append(contextHint.take(600))
                    }
                    val resp = try {
                        withTimeoutOrNull(45_000L) {
                            mesh.chatDirect(
                                modelAlias = modelAlias,
                                messages = listOf(
                                    SolMeshClient.ChatMessage("system", spec.systemPrompt),
                                    SolMeshClient.ChatMessage("user", userPrompt),
                                ),
                                maxTokens = 700,
                                reasoningEffort = "low",
                            )
                        }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Throwable) {
                        null
                    }
                    val text = resp?.text?.trim().orEmpty().ifBlank { "（该专家通道暂未返回内容）" }
                    val ms = ((System.nanoTime() - s0) / 1_000_000L).coerceAtLeast(1L)
                    onProgress("✓ ${spec.role} (${spec.badge}) 已完成推演 (${ms}ms)")
                    SpecialistOutput(spec.role, spec.badge, text, ms)
                }
            }.map { it.await() }
        }

        onProgress("⚖️ 终审仲裁官正在交叉质证 3 位专家结论并合成终极报告…")
        val debateDossier = buildString {
            append("用户核心命题：").append(cleanTopic).append("\n\n")
            specialistOutputs.forEach { sp ->
                append("### 【").append(sp.role).append(" · ").append(sp.badge).append("】\n")
                append(sp.content).append("\n\n")
            }
        }
        val synthesisResp = try {
            withTimeoutOrNull(60_000L) {
                mesh.chatDirect(
                    modelAlias = modelAlias,
                    messages = listOf(
                        SolMeshClient.ChatMessage(
                            "system",
                            "你是多智能体蜂群的【终审仲裁官】。请融合 3 位专家的独立推演，去伪存真、化解分歧，输出一份逻辑严密、可直接落地执行的 Markdown 终极决策报告（包含：核心结论、最优执行路线图、关键对比/数据与立即可做行动清单）。",
                        ),
                        SolMeshClient.ChatMessage("user", debateDossier),
                    ),
                    maxTokens = 1_600,
                    reasoningEffort = "high",
                )
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        }

        val finalMd = synthesisResp?.text?.trim().orEmpty().ifBlank {
            buildString {
                append("## 🐝 多智能体蜂群推演报告：").append(cleanTopic).append("\n\n")
                specialistOutputs.forEach { sp ->
                    append("### ").append(sp.role).append(" (").append(sp.badge).append(")\n")
                    append(sp.content).append("\n\n")
                }
            }.trim()
        }
        val totalMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
        onProgress("✓ 蜂群共议完成 (${totalMs}ms)")
        SwarmResult(
            topic = cleanTopic,
            specialists = specialistOutputs,
            finalSynthesis = finalMd,
            totalMs = totalMs,
        )
    }
}
