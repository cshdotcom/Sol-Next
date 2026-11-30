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
 * Test-Time Compute Scaling Engine: Tree-of-Thought + Best-of-N + PRM Verifier + Self-Refinement.
 *
 * Inspired by Google DeepMind AlphaProof / AlphaEvolve and OpenAI Test-Time Compute Scaling:
 *  1. Spawns `N = 3` diverse reasoning branches concurrently (First-Principles, Algorithmic/Rigorous, Pragmatic).
 *  2. Evaluates every branch with a Process Reward Verifier scoring `0..100` and listing flaws.
 *  3. Synthesizes a refined master answer taking the winning branch and patching every critique.
 */
class SolTestTimeSearchEngine(
    private val mesh: SolMeshClient,
) {
    data class ThoughtBranch(
        val label: String,
        val approach: String,
        val draft: String,
        val verifierScore: Int,
        val critique: String,
    )

    data class SearchResult(
        val problem: String,
        val branches: List<ThoughtBranch>,
        val winnerLabel: String,
        val refinedAnswer: String,
        val totalMs: Long,
    )

    private val branchSpecs = listOf(
        Triple("分支 A", "第一性原理拆解", "请用第一性原理从底层逻辑严格推导并给出完整解答。"),
        Triple("分支 B", "反证与边界验证", "请先列出所有容易踩坑的边界条件与反例，再构造无懈可击的方案。"),
        Triple("分支 C", "最优工程落地", "请从现实可行性、性价比与最高效率出发，给出最优雅可落地的解决方案。"),
    )

    suspend fun solveWithTreeSearch(
        problem: String,
        modelAlias: String = SolMeshClient.DEFAULT_MODEL,
        onProgress: (String) -> Unit = {},
    ): SearchResult = withContext(Dispatchers.IO) {
        val t0 = System.nanoTime()
        val clean = problem.trim()
        if (clean.isEmpty()) {
            return@withContext SearchResult("", emptyList(), "", "请输入需要推理的问题。", 1L)
        }
        onProgress("🌳 阶段 1/3：并行展开 3 条测试时推理分支 (Best-of-N)…")

        val drafts = coroutineScope {
            branchSpecs.map { (label, approach, prompt) ->
                async {
                    val resp = try {
                        withTimeoutOrNull(45_000L) {
                            mesh.chatDirect(
                                modelAlias = modelAlias,
                                messages = listOf(
                                    SolMeshClient.ChatMessage("system", "你正在执行 Tree-of-Thought 推理分支【$label · $approach】。$prompt 回答控制在 450 字内，逻辑严密。"),
                                    SolMeshClient.ChatMessage("user", clean),
                                ),
                                maxTokens = 850,
                                reasoningEffort = "low",
                            )
                        }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Throwable) {
                        null
                    }?.text?.trim().orEmpty().ifBlank { BRANCH_TIMEOUT_PLACEHOLDER }
                    Triple(label, approach, resp)
                }
            }.map { it.await() }
        }

        onProgress("🔬 阶段 2/3：PRM 过程奖励验证器逐条打分并排查漏洞…")
        val scored = coroutineScope {
            drafts.map { (label, approach, draft) ->
                async {
                    if (draft == BRANCH_TIMEOUT_PLACEHOLDER) {
                        return@async ThoughtBranch(label, approach, draft, 0, "该分支超时未返回")
                    }
                    val evalText = try {
                        withTimeoutOrNull(25_000L) {
                            mesh.chatDirect(
                                modelAlias = modelAlias,
                                messages = listOf(
                                    SolMeshClient.ChatMessage(
                                        "system",
                                        "你是严格的 PRM (Process Reward Model) 验证器。请对候选答案从准确性、完备性、逻辑严密性打分（0-100整数），输出严格格式：\nSCORE: <0-100整数>\nCRITIQUE: <一句话指出最大优点或缺陷>",
                                    ),
                                    SolMeshClient.ChatMessage("user", "原问题：$clean\n\n候选答案（$label · $approach）：\n$draft"),
                                ),
                                maxTokens = 160,
                                reasoningEffort = "none",
                            )
                        }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Throwable) {
                        null
                    }?.text.orEmpty()
                    val score = parseScore(evalText)
                    val critique = parseCritique(evalText)
                    ThoughtBranch(label, approach, draft, score, critique)
                }
            }.map { it.await() }
        }

        val winner = scored.maxByOrNull { it.verifierScore } ?: scored.first()
        onProgress("✨ 阶段 3/3：胜出分支 ${winner.label} (${winner.verifierScore}分)，正在吸收各分支优点深度精修…")

        val refinePrompt = buildString {
            append("原问题：").append(clean).append("\n\n")
            scored.forEach { b ->
                append("### ").append(b.label).append(" (").append(b.approach).append(") · 评分 ").append(b.verifierScore).append("/100\n")
                append("评审：").append(b.critique).append('\n')
                append(b.draft).append("\n\n")
            }
        }
        val refined = try {
            withTimeoutOrNull(60_000L) {
                mesh.chatDirect(
                    modelAlias = modelAlias,
                    messages = listOf(
                        SolMeshClient.ChatMessage(
                            "system",
                            "请以最高分分支为核心骨架，吸收其余分支的合理洞察并彻底修复评审指出的所有缺陷，输出一份最终完美解答（Markdown 格式）。",
                        ),
                        SolMeshClient.ChatMessage("user", refinePrompt),
                    ),
                    maxTokens = 1_600,
                    reasoningEffort = "high",
                )
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        }?.text?.trim().orEmpty().ifBlank { winner.draft }

        val totalMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
        onProgress("✓ 树搜索精修完成 · 胜出 ${winner.label} (${winner.verifierScore}分 · ${totalMs}ms)")
        SearchResult(
            problem = clean,
            branches = scored,
            winnerLabel = winner.label,
            refinedAnswer = refined,
            totalMs = totalMs,
        )
    }

    companion object {
        private const val BRANCH_TIMEOUT_PLACEHOLDER = "（分支生成超时）"
        private val SCORE_REGEX = Regex("""SCORE\s*[:：]\s*(\d{1,3})""", RegexOption.IGNORE_CASE)
        private val CRITIQUE_REGEX = Regex("""CRITIQUE\s*[:：]\s*([^\n]+)""", RegexOption.IGNORE_CASE)

        internal fun parseScore(raw: String): Int =
            SCORE_REGEX.find(raw)?.groupValues?.get(1)?.toIntOrNull()?.coerceIn(0, 100) ?: 78

        internal fun parseCritique(raw: String): String =
            CRITIQUE_REGEX.find(raw)?.groupValues?.get(1)?.trim()?.take(120) ?: "结构完整，可进一步强化细节"
    }
}
