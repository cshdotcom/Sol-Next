/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project (v9.5.0 Private Hyper-Agent)
 */

package ai.sol.next.core.hyper

import ai.sol.next.core.frontier.SolCodeSandboxEngine
import ai.sol.next.core.frontier.SolDeepResearchEngine
import ai.sol.next.core.frontier.SolKnowledgeGraphEngine
import ai.sol.next.core.net.SolMeshClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.Locale

/**
 * **Sol Next v9.5.0 — Unbounded Parallel Multi-Agent Subagent Orchestrator (`parallel_subagents`)**
 *
 * Replicates Antigravity's parallel multi-subagent fan-out & reactive event-driven wakeup:
 *  - Spawns isolated specialized workers concurrently (`research`, `browser`, `protocol`, `analyst`)
 *    with **NO artificial concurrency cap** by default (`maxParallel = Int.MAX_VALUE`), while still
 *    respecting an explicit finite cap if a caller or test supplies one.
 *  - Workers run with fast-tier low-latency reasoning (`SolModelTierRouter.selectForSubagentWorker`)
 *    and have direct access to `SolHyperBrowserPort`, `SolDeepResearchEngine`, `SolCodeSandboxEngine`,
 *    `SolKnowledgeGraphEngine`, and MCP/A2A tools.
 *  - Fault-isolated: one worker timing out or hitting a CAPTCHA/429 blocker never crashes sibling workers.
 *  - Chief Synthesizer merges verified outputs into one concise, structured report with exact speedup telemetry.
 */
class SolHyperOrchestrator(
    private val mesh: SolMeshClient? = null,
    private val browser: SolHyperBrowserPort? = null,
    private val deepResearch: SolDeepResearchEngine? = null,
    private val knowledgeGraph: SolKnowledgeGraphEngine? = null,
    private val mcpToolProvider: (suspend (mode: String, target: String, toolName: String, argsJson: String) -> String)? = null,
    private val reportQueryProvider: ((op: String, query: String) -> String)? = null,
    private val maxParallel: Int = Int.MAX_VALUE,
) {
    @Serializable
    data class SubagentTaskSpec(
        val id: String = "",
        val role: String = "analyst", // research | browser | protocol | analyst
        val goal: String,
        val url: String = "",
        val stepsJson: String = "",
        val computeExpr: String = "",
        val mcpTarget: String = "",
        val mcpTool: String = "",
        val mcpArgsJson: String = "{}",
        val timeoutMs: Long = 25_000L,
    )

    data class SubagentResult(
        val id: String,
        val role: String,
        val goal: String,
        val ok: Boolean,
        val output: String,
        val elapsedMs: Long,
        val blockerKind: String = "",
    )

    data class OrchestrationReport(
        val overallGoal: String,
        val workers: List<SubagentResult>,
        val synthesis: String,
        val wallMs: Long,
        val sumWorkerMs: Long,
    ) {
        val speedupRatio: Float
            get() = if (wallMs > 0L) (sumWorkerMs.toFloat() / wallMs.toFloat()).coerceAtLeast(1f) else 1f

        fun toCompactToolOutput(maxChars: Int = 4_200): String = buildString {
            val okCount = workers.count { it.ok }
            append("⚡ 多智能体并行完成：$okCount/${workers.size} 成功 · 墙钟耗时 ${wallMs}ms (累计单路 ${sumWorkerMs}ms · 并发加速 ${"%.1f".format(Locale.US, speedupRatio)}×)\n\n")
            if (synthesis.isNotBlank()) {
                append("### 综合结论\n").append(synthesis.take(1_600)).append("\n\n")
            }
            append("### 各子智能体实测回传\n")
            workers.forEach { w ->
                val mark = if (w.ok) "✓" else "✗"
                append("- $mark [${w.role}:${w.id}] (${w.elapsedMs}ms) ${w.goal.take(40)}\n  ${w.output.replace("\n", " ").take(420)}\n")
            }
        }.trim().take(maxChars)
    }

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    fun parseTasksJson(rawJson: String): List<SubagentTaskSpec> {
        val clean = rawJson.trim()
        if (clean.isEmpty()) return emptyList()
        return runCatching {
            json.parseToJsonElement(clean).jsonArray.mapIndexedNotNull { idx, el ->
                val o = runCatching { el.jsonObject }.getOrNull() ?: return@mapIndexedNotNull null
                val goal = o["goal"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                val url = o["url"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                if (goal.isEmpty() && url.isEmpty()) return@mapIndexedNotNull null
                SubagentTaskSpec(
                    id = o["id"]?.jsonPrimitive?.contentOrNull?.ifBlank { null } ?: "w${idx + 1}",
                    role = o["role"]?.jsonPrimitive?.contentOrNull?.lowercase(Locale.ROOT)?.ifBlank { null }
                        ?: if (url.isNotEmpty()) "browser" else "analyst",
                    goal = goal.ifBlank { "提取并总结 $url" },
                    url = url,
                    stepsJson = o["steps_json"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    computeExpr = o["compute_expr"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    mcpTarget = o["mcp_target"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    mcpTool = o["mcp_tool"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    mcpArgsJson = o["mcp_args"]?.jsonPrimitive?.contentOrNull ?: "{}",
                    timeoutMs = (o["timeout_ms"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 25_000L).coerceIn(2_000L, 45_000L),
                )
            }
        }.getOrDefault(emptyList())
    }

    suspend fun fanOutAndSynthesize(
        overallGoal: String,
        tasks: List<SubagentTaskSpec>,
        modelAlias: String = SolMeshClient.DEFAULT_MODEL,
        synthesizeWithLlm: Boolean = true,
        onProgress: (String) -> Unit = {},
    ): OrchestrationReport = withContext(Dispatchers.IO) {
        val wallStart = System.nanoTime()
        if (tasks.isEmpty()) {
            return@withContext OrchestrationReport(overallGoal, emptyList(), "未提供可并行执行的子任务。", 1L, 0L)
        }
        val rolePreview = tasks.take(4).joinToString(" · ") { it.goal.take(10) }
        onProgress("⚡ 已智能拆解并派出 ${tasks.size} 位分身全速并行处理（${rolePreview.take(42)}）")

        val sem = if (maxParallel in 1 until Int.MAX_VALUE) Semaphore(maxParallel) else null
        val results = coroutineScope {
            tasks.mapIndexed { idx, task ->
                async {
                    val runOne: suspend () -> SubagentResult = {
                        val workerId = task.id.ifBlank { "w${idx + 1}" }
                        val roleZh = when (task.role.lowercase()) {
                            "browser" -> "网页速读分身"
                            "research" -> "资料调研分身"
                            "protocol" -> "工具直连分身"
                            else -> "综合分析分身"
                        }
                        val t0 = System.nanoTime()
                        onProgress("⚡ $roleZh 正在处理：${task.goal.take(30)}")
                        val res = try {
                            withTimeoutOrNull(task.timeoutMs) {
                                executeWorker(workerId, task, modelAlias)
                            } ?: SubagentResult(
                                id = workerId,
                                role = task.role,
                                goal = task.goal,
                                ok = false,
                                output = "子任务超时，已自动跳过以免拖慢整体。",
                                elapsedMs = elapsedMs(t0),
                                blockerKind = "TIMEOUT",
                            )
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (t: Throwable) {
                            SubagentResult(
                                id = workerId,
                                role = task.role,
                                goal = task.goal,
                                ok = false,
                                output = "子任务遇到短暂波动：${t.message.orEmpty().take(100)}",
                                elapsedMs = elapsedMs(t0),
                                blockerKind = "ERROR",
                            )
                        }
                        onProgress("${if (res.ok) "✓" else "⚠"} $roleZh 已完成：${task.goal.take(24)}")
                        res
                    }
                    if (sem != null) sem.withPermit { runOne() } else runOne()
                }
            }.awaitAll()
        }

        val synthesis = if (synthesizeWithLlm && mesh != null && mesh.hasUsableChatEndpoint() && results.size >= 2) {
            val dossier = buildString {
                append("总目标：").append(overallGoal).append("\n\n")
                results.forEach { r ->
                    append("【${r.role}:${r.id} | ok=${r.ok}】目标=${r.goal}\n${r.output.take(900)}\n\n")
                }
            }
            val tier = SolModelTierRouter.selectForStep(
                primaryModelAlias = modelAlias,
                isMultiAgentSynthesis = true,
            )
            runCatching {
                withTimeoutOrNull(30_000L) {
                    mesh.chatDirect(
                        modelAlias = tier.modelAlias,
                        messages = listOf(
                            SolMeshClient.ChatMessage(
                                "system",
                                "你是多智能体并发总控仲裁官。请把各并发子智能体的实测结果去重、交叉核验并合并为一份精炼、结构化的最终结论（不超过 450 字）。",
                            ),
                            SolMeshClient.ChatMessage("user", dossier),
                        ),
                        maxTokens = 700,
                        reasoningEffort = "low",
                    )?.text?.trim().orEmpty()
                }
            }.getOrNull().orEmpty()
        } else ""

        val wallMs = elapsedMs(wallStart)
        val sumMs = results.sumOf { it.elapsedMs }
        OrchestrationReport(
            overallGoal = overallGoal,
            workers = results,
            synthesis = synthesis,
            wallMs = wallMs,
            sumWorkerMs = sumMs,
        )
    }

    private suspend fun executeWorker(
        workerId: String,
        task: SubagentTaskSpec,
        modelAlias: String,
    ): SubagentResult {
        val t0 = System.nanoTime()
        return when (task.role.lowercase(Locale.ROOT)) {
            "browser" -> {
                val port = browser ?: SolFastHttpBrowserPort()
                val parsedSteps = if (task.stepsJson.isNotBlank()) {
                    SolBrowserStepParser.parseSteps(task.stepsJson)
                } else {
                    listOf(BrowserStep(op = "open", url = task.url), BrowserStep(op = "dom_snapshot"))
                }
                val br = port.executeBatch(
                    BrowserBatchRequest(
                        tabId = "sub-$workerId",
                        steps = parsedSteps,
                        timeoutMs = task.timeoutMs,
                    ),
                )
                SubagentResult(
                    id = workerId,
                    role = "browser",
                    goal = task.goal,
                    ok = br.ok && br.blocker == null,
                    output = br.toCompactToolOutput(1_200),
                    elapsedMs = elapsedMs(t0),
                    blockerKind = br.blocker?.kind.orEmpty(),
                )
            }

            "research" -> {
                val parts = mutableListOf<String>()
                if (task.url.isNotBlank()) {
                    val port = browser ?: SolFastHttpBrowserPort()
                    val br = port.executeBatch(
                        BrowserBatchRequest(
                            tabId = "res-$workerId",
                            steps = listOf(BrowserStep(op = "http_fetch", url = task.url)),
                            timeoutMs = task.timeoutMs,
                        ),
                    )
                    parts += br.toCompactToolOutput(900)
                }
                val dr = deepResearch
                if (dr != null) {
                    val hits = runCatching { dr.quickWebSearch(task.goal, maxResults = 4) }.getOrDefault(emptyList())
                    if (hits.isNotEmpty()) {
                        parts += SolDeepResearchEngine.formatQuickSearchContext(hits).take(900)
                    }
                }
                val m = mesh
                if (parts.isEmpty() && m != null && m.hasUsableChatEndpoint()) {
                    val fast = SolModelTierRouter.selectForSubagentWorker(modelAlias)
                    val ans = runCatching {
                        m.chatDirect(
                            modelAlias = fast.modelAlias,
                            messages = listOf(
                                SolMeshClient.ChatMessage("system", "你是高速调研子智能体，请简明准确回答核心事实（250字内）。"),
                                SolMeshClient.ChatMessage("user", task.goal),
                            ),
                            maxTokens = 450,
                            reasoningEffort = fast.reasoningEffort,
                        )?.text?.trim().orEmpty()
                    }.getOrDefault("")
                    if (ans.isNotBlank()) parts += ans
                }
                val combined = parts.joinToString("\n").ifBlank { "未检索到公开结果。" }
                SubagentResult(workerId, "research", task.goal, parts.isNotEmpty(), combined, elapsedMs(t0))
            }

            "protocol" -> {
                val parts = mutableListOf<String>()
                var hadFailure = false
                if (task.computeExpr.isNotBlank()) {
                    val calc = SolCodeSandboxEngine.evalMath(task.computeExpr)
                    if (!calc.ok) hadFailure = true
                    parts += "计算(${task.computeExpr}): ${calc.summary}"
                }
                if (task.mcpTool.isNotBlank() && mcpToolProvider != null) {
                    val mcpOut = mcpToolProvider.invoke("mcp_call", task.mcpTarget, task.mcpTool, task.mcpArgsJson).trim()
                    val mcpFailed = mcpOut.isBlank() ||
                        mcpOut.startsWith("✗") ||
                        mcpOut.startsWith("ERROR", ignoreCase = true) ||
                        mcpOut.startsWith("失败") ||
                        mcpOut.startsWith("MCP 调用失败") ||
                        mcpOut.startsWith("MCP 调用异常") ||
                        mcpOut.startsWith("MCP 工具报错") ||
                        mcpOut.startsWith("未知") ||
                        mcpOut.startsWith("未找到") ||
                        mcpOut.startsWith("不支持")
                    if (mcpFailed) hadFailure = true
                    if (mcpOut.isNotBlank()) parts += mcpOut
                }
                if (knowledgeGraph != null) {
                    val kg = knowledgeGraph.formatPromptContext(task.goal, maxChars = 400)
                    if (kg.isNotBlank()) parts += "知识图谱:\n$kg"
                }
                if (reportQueryProvider != null && parts.isEmpty()) {
                    val rep = reportQueryProvider.invoke("search", task.goal)
                    if (rep.isNotBlank()) parts += rep.take(500)
                }
                val combined = parts.joinToString("\n").ifBlank { "协议子通道暂无匹配数据。" }
                SubagentResult(workerId, "protocol", task.goal, parts.isNotEmpty() && !hadFailure, combined, elapsedMs(t0))
            }

            else -> {
                val fast = SolModelTierRouter.selectForSubagentWorker(modelAlias)
                val m = mesh
                val out = if (m != null && m.hasUsableChatEndpoint()) {
                    runCatching {
                        m.chatDirect(
                            modelAlias = fast.modelAlias,
                            messages = listOf(
                                SolMeshClient.ChatMessage("system", "你是极速并发分析子智能体（Flash 通道），请直接输出清晰、可执行的结论要点（300字内）。"),
                                SolMeshClient.ChatMessage("user", task.goal),
                            ),
                            maxTokens = 500,
                            reasoningEffort = fast.reasoningEffort,
                        )?.text?.trim().orEmpty()
                    }.getOrDefault("")
                } else ""
                val finalOut = out.ifBlank { "子智能体离线分析完成：${task.goal}" }
                SubagentResult(workerId, "analyst", task.goal, out.isNotBlank(), finalOut, elapsedMs(t0))
            }
        }
    }

    private fun elapsedMs(t0: Long): Long = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
}
