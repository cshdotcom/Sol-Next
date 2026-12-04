/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project (v9.5.0 Universal Auto-Swarm Director)
 */

package ai.sol.next.core.hyper

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * **Sol Next v9.5.0 — Universal Always-On Multi-Agent Auto-Swarm Director (`SolAutoSwarmDirector`)**
 *
 * Automatically turns ANY multi-step or complex user request into a true concurrent multi-agent
 * swarm starting at `t = 0 ms` — without requiring the user to say "parallel" and WITHOUT adding
 * latency or wasting tokens on simple commands:
 *
 *  - **Zero-Token Concurrent Pre-Swarm** (`t = 0 ms`, runs strictly in parallel while target app loads):
 *    1. *Action Teleport Worker*: Deep-link teleports directly into the target App's live search results.
 *    2. *Web Pre-Fetch Workers*: Parallel 150ms HTTP fetch of up to 4 URLs in the prompt.
 *    3. *Memory & Knowledge Worker*: Parallel local recall of Goals, Spark Notes & 135+ App Playbooks.
 *    4. *Network Pre-Warm Worker*: Parallel TLS 1.3 + HTTP/2 socket warmup for ANY custom LLM provider.
 *  - **Automatic Complex-Task Fan-Out Blueprint**:
 *    Detects complex multi-dimensional problems (bargaining/price-compare, travel/strategy planning,
 *    multi-criteria analysis, deep research) and arms the main planner with a ready-made parallel
 *    subagent split (up to 6 concurrent workers) + zero-code natural-language progress narration.
 */
object SolAutoSwarmDirector {
    // Non-blocking daemon scope for connection pre-warming so `coroutineScope` in `runZeroWaitPreSwarm`
    // NEVER blocks up to 1,200ms waiting on TLS/socket warmup after speculative actions finish!
    private val warmScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    enum class SwarmArchetype(val labelZh: String) {
        TRIVIAL_DIRECT("直达模式"),
        COMPOUND_APP_BLITZ("多路极速冲锋"),
        COMMERCE_BARGAIN_SWARM("全网情报与讲价蜂群"),
        COMPLEX_RESEARCH_SWARM("多维并发深度调研蜂群"),
        MULTI_WEB_SWARM("多网页无头并发蜂群"),
    }

    data class SwarmBlueprint(
        val archetype: SwarmArchetype,
        val shouldActivateSwarm: Boolean,
        val workerRolesZh: List<String> = emptyList(),
        val parallelSubgoals: List<String> = emptyList(),
        val plannerDirective: String = "",
        val liveHeadline: String = "",
    )

    data class PreSwarmBriefing(
        val blueprint: SwarmBlueprint,
        val actionOut: String = "",
        val webDigests: List<String> = emptyList(),
        val localRecallDigest: String = "",
        val elapsedMs: Long = 0L,
    ) {
        fun formatForTurnZero(): String = buildString {
            if (actionOut.isNotBlank()) appendLine(actionOut)
            if (webDigests.isNotEmpty()) {
                appendLine("[⚡ t=0ms 并发静默直读网页完成（无需再开浏览器）]")
                webDigests.forEach { appendLine(it) }
            }
            if (localRecallDigest.isNotBlank()) {
                appendLine("[⚡ 本地闪念与长期目标并行召回]")
                appendLine(localRecallDigest)
            }
        }.trim()
    }

    private val BARGAIN_OR_COMPARE_REGEX = Regex(
        """(?:讲价|砍价|还价|议价|比价|找.*最便宜|找.*最低价|找.*靠谱|找个卖|找一家卖|值不值得买|推荐哪款|避坑|防坑|对比)""",
    )
    private val COMPLEX_PLAN_OR_RESEARCH_REGEX = Regex(
        """(?:规划|攻略|方案|深度调研|全面分析|详细分析|系统总结|优缺点|怎么选|路线图|日程安排|周报|竞品分析|多维度|对比.*和|分析一下|帮我研究)""",
    )

    /** Classifies ANY user intent into an optimal multi-agent swarm blueprint in `< 0.05 ms` (0 tokens). */
    fun planForIntent(
        userIntent: String,
        routePlan: SolProtocolFastRouter.RoutePlan,
        hasLeadingApp: Boolean,
        speculativeQuery: String,
    ): SwarmBlueprint {
        val clean = userIntent.trim()
        if (clean.length < 5) {
            return SwarmBlueprint(SwarmArchetype.TRIVIAL_DIRECT, shouldActivateSwarm = false)
        }

        // 1. Multi-URL or Single-URL web swarm
        if (routePlan.extractedUrls.isNotEmpty()) {
            val count = routePlan.extractedUrls.size
            return SwarmBlueprint(
                archetype = SwarmArchetype.MULTI_WEB_SWARM,
                shouldActivateSwarm = true,
                workerRolesZh = listOf("无头速读分身 × $count", "要点核验分身", "结论汇总分身"),
                parallelSubgoals = routePlan.extractedUrls.map { "提取并核验网页核心数据：$it" },
                liveHeadline = "⚡ 蜂群已同步出动（$count 路网页无头并发速读中）",
                plannerDirective = "[⚡ Sol 全自动蜂群] 已在 t=0ms 并发预读网页正文；优先直接基于已预读正文提炼并一步汇总交付，仅当当前工具列表提供网页/并发检索工具且确需深挖未读链接时再补充抓取！",
            )
        }

        // 2. Shopping / Bargaining / Price-Comparison Swarm ("去淘宝上找个卖5090的商家，讲价")
        if (BARGAIN_OR_COMPARE_REGEX.containsMatchIn(clean)) {
            val topic = speculativeQuery.ifBlank { clean.take(18) }
            val roles = buildList {
                if (hasLeadingApp) add("行动冲锋分身")
                add("行情底价分身")
                add("避坑核查分身")
                if (clean.contains("讲价") || clean.contains("砍价") || clean.contains("还价")) add("谈判话术分身")
            }
            return SwarmBlueprint(
                archetype = SwarmArchetype.COMMERCE_BARGAIN_SWARM,
                shouldActivateSwarm = true,
                workerRolesZh = roles,
                parallelSubgoals = listOf(
                    "核查「$topic」当下合理行情区间与靠谱版本",
                    "避开广告位与低价定金/假货陷阱",
                    "准备简短诚恳的高成交讲价或筛选话术",
                ),
                liveHeadline = "⚡ 蜂群同步出动（${roles.joinToString(" · ")}）",
                plannerDirective = "[⚡ Sol 购物与讲价蜂群指令] 你拥有极速行动与多路情报协同能力：1) 若行动分身已 0ms 直达搜索结果页，直接跳过推广广告选高评分靠谱店铺，用 `ui_action_chain`（若当前工具列表可用）1 轮连招点进店铺并直达「客服」；2) 若需跨平台查行情底价且当前工具列表已启用并发调研工具，可并行调研，否则直接使用当前可用工具高效完成；3) 讲价话术简短直击底价（诚心要、问现货实付最低价、合适即拍），涉及最终改价支付必须由用户确认。",
            )
        }

        // 3. Complex Multi-Dimensional Planning / Deep Research Swarm (ANY open-ended complex problem!)
        if (routePlan.lane == SolProtocolFastRouter.RouteLane.PARALLEL_FANOUT ||
            (COMPLEX_PLAN_OR_RESEARCH_REGEX.containsMatchIn(clean) && clean.length >= 10)
        ) {
            val roles = listOf("资料调研分身", "方案对比分身", "避坑核验分身", "首席汇总官")
            return SwarmBlueprint(
                archetype = SwarmArchetype.COMPLEX_RESEARCH_SWARM,
                shouldActivateSwarm = true,
                workerRolesZh = roles,
                parallelSubgoals = listOf("核心事实与最新动态", "多方案/价格横向对比", "真实口碑与避坑要点", "一步可执行清单"),
                liveHeadline = "⚡ 多分身并行攻坚中（${roles.joinToString(" · ")}）",
                plannerDirective = "[⚡ Sol 复杂任务蜂群指令] 检测到复杂多维度问题！仅当当前工具列表已启用多智能体并发工具时再并发拆分提速；若当前工具列表未提供该工具，则直接用当前可用工具围绕核心维度高效完成并结构化交付，严禁调用未提供的工具！",
            )
        }

        // 4. Compound App Mission (ANY App + search/action: "打开抖音搜雷军最新视频并看评论")
        if (hasLeadingApp && (speculativeQuery.isNotBlank() || clean.length >= 9)) {
            val roles = listOf("0ms直达分身", "专家图谱分身", "记忆召回分身")
            return SwarmBlueprint(
                archetype = SwarmArchetype.COMPOUND_APP_BLITZ,
                shouldActivateSwarm = true,
                workerRolesZh = roles,
                liveHeadline = "⚡ 极速协同启动（${roles.joinToString(" · ")}）",
                plannerDirective = "[⚡ Sol 极速直达指令] 已同步启动 0ms 直达与专家图谱：优先用当前工具列表中的 `ui_action_chain`（或 `app_open` / `ui_click` + `ui_type`）将连续确定性操作合并推进，绝不调用当前工具列表之外的工具！",
            )
        }

        return SwarmBlueprint(SwarmArchetype.TRIVIAL_DIRECT, shouldActivateSwarm = false)
    }

    /**
     * Executes all zero-token / ultra-fast `t = 0 ms` pre-swarm workers **strictly in parallel**
     * with a hard [wallCapMs] budget so the foreground action is NEVER delayed by background workers!
     */
    suspend fun runZeroWaitPreSwarm(
        blueprint: SwarmBlueprint,
        urlsToPrefetch: List<String>,
        browserPort: SolHyperBrowserPort?,
        superHub: SolSuperHubEngine?,
        queryForLocalRecall: String,
        wallCapMs: Long = 2_000L,
        actionWorker: suspend () -> String,
        connectionWarmWorker: suspend () -> Unit,
    ): PreSwarmBriefing {
        val t0 = System.nanoTime()
        // Launch TLS/socket pre-warm OUTSIDE the structured `coroutineScope` so startup returns
        // immediately once `actionWorker` + local recall + web prefetch complete (ZERO 1,200ms warmup stall!).
        warmScope.launch {
            withTimeoutOrNull(1_200L) { runCatching { connectionWarmWorker() } }
        }
        return coroutineScope {
            val actionDeferred = async(Dispatchers.IO) {
                runCatching { actionWorker() }.getOrDefault("")
            }
            val recallDeferred = async(Dispatchers.Default) {
                runCatching { buildLocalRecallDigest(superHub, queryForLocalRecall) }.getOrDefault("")
            }
            val webDeferred = if (urlsToPrefetch.isNotEmpty()) {
                val port = browserPort ?: SolFastHttpBrowserPort()
                async(Dispatchers.IO) {
                    withTimeoutOrNull(wallCapMs) {
                        coroutineScope {
                            urlsToPrefetch.take(4).mapIndexed { idx, u ->
                                async(Dispatchers.IO) {
                                    val r = runCatching {
                                        port.executeBatch(
                                            BrowserBatchRequest(
                                                tabId = "pre_$idx",
                                                steps = listOf(BrowserStep(op = "http_fetch", url = u)),
                                                timeoutMs = wallCapMs,
                                            ),
                                        )
                                    }.getOrNull()
                                    if (r != null && r.ok && r.domSummary.length >= 50) {
                                        "• [${r.title.ifBlank { u }}] ($u)\n${r.domSummary.take(1_500)}"
                                    } else null
                                }
                            }.mapNotNull { it.await() }
                        }
                    }.orEmpty()
                }
            } else null

            val actionOut = actionDeferred.await()
            val recallOut = recallDeferred.await()
            val webOut = webDeferred?.await().orEmpty()

            val elapsed = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
            PreSwarmBriefing(
                blueprint = blueprint,
                actionOut = actionOut,
                webDigests = webOut,
                localRecallDigest = recallOut,
                elapsedMs = elapsed,
            )
        }
    }

    private fun buildLocalRecallDigest(superHub: SolSuperHubEngine?, query: String): String {
        if (superHub == null || query.isBlank()) return ""
        val terms = query.split(Regex("""[\s，,。！？!?、]+""")).filter { it.length >= 2 }.take(3)
        val matchedNotes = terms.flatMap { superHub.searchNotes(it, limit = 2) }.distinctBy { it.id }.take(3)
        val activeGoals = superHub.goals.value.filter { !it.completed }.take(3)
        if (matchedNotes.isEmpty() && activeGoals.isEmpty()) return ""
        return buildString {
            if (matchedNotes.isNotEmpty()) {
                appendLine("相关本地闪念：")
                matchedNotes.forEach { appendLine("- ${it.content.take(100)}") }
            }
            if (activeGoals.isNotEmpty()) {
                appendLine("进行中的长期目标：")
                activeGoals.forEach { appendLine("- ${it.title} (${it.doneSteps}/${it.steps.size.coerceAtLeast(1)})") }
            }
        }.trim()
    }
}
