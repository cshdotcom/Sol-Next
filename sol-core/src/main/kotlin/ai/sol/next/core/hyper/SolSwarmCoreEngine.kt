/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.core.hyper

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * **Sol Next v9.5.5 Multi-Engineering-Core & Swarm Parallel Collaboration Engine**
 *
 * Orchestrates 5 specialized engineering cores collaborating concurrently across multi-core
 * CPUs + Kotlin structured concurrency + a shared lock-free [SwarmBlackboard]:
 *
 *  1. **PERCEPTION_CORE (`感知融合核`)**: Overlaps Accessibility tree capture, HardwareBuffer screen
 *     capture, Rust SIMD dHash/luma analysis, Multi-Pass OCR (Chinese + Latin + Bright-Stroke +
 *     PaddleOCR ONNX), and QR decoding concurrently.
 *  2. **PLANNER_ATLAS_CORE (`规划图谱核`)**: Resolves 460+ mainstream app playbooks, learned app
 *     shortcuts, Deep-Link URI teleportation, RSI skills, and zero-drift instruction contracts.
 *  3. **SWARM_WORKER_CORE (`蜂群并行核`)**: Fans out independent read-only tool batches and
 *     multi-target `swarm_parallel` research/compute/playbook tasks concurrently with bounded
 *     concurrency, deterministic ordering, and mid-flight steer preemption.
 *  4. **ACTION_SPECULATIVE_CORE (`极速执行核`)**: Executes mid-SSE speculative app pre-launch,
 *     1-step Deep-Link teleportation, event-driven UI settle, and fused game gesture bursts.
 *  5. **VERIFIER_GUARD_CORE (`核验守护核`)**: Runs deterministic pre-action redline/prohibition
 *     guards, CAPTCHA human-handoff guards, live steer preemption, and post-action diff checks.
 */
object SolSwarmCoreEngine {

    enum class EngineeringCore(val labelZh: String, val shortTag: String) {
        PERCEPTION_CORE("感知融合核", "感知"),
        PLANNER_ATLAS_CORE("规划图谱核", "规划"),
        SWARM_WORKER_CORE("蜂群并行核", "蜂群"),
        ACTION_SPECULATIVE_CORE("极速执行核", "执行"),
        VERIFIER_GUARD_CORE("核验守护核", "守护"),
    }

    data class SwarmTelemetrySnapshot(
        val activeCores: Set<EngineeringCore>,
        val activeWorkers: Int,
        val totalParallelBatches: Long,
        val totalFanOutTasks: Long,
        val totalWallTimeSavedMs: Long,
        val cpuCoreCount: Int,
    ) {
        val summaryBadge: String
            get() {
                val coreCount = activeCores.size.coerceAtLeast(1)
                val savedStr = if (totalWallTimeSavedMs >= 100L) {
                    " · 已加速 ${if (totalWallTimeSavedMs >= 1_000L) "%.1fs".format(totalWallTimeSavedMs / 1000.0) else "${totalWallTimeSavedMs}ms"}"
                } else ""
                val workerStr = if (activeWorkers > 1) " · ${activeWorkers}路蜂群" else ""
                return "${coreCount}核并行$workerStr$savedStr"
            }
    }

    /**
     * Tool names that are strictly read-only / non-UI-mutating and therefore 100% safe to execute
     * concurrently across Swarm worker coroutines when an LLM emits multiple calls in one turn.
     */
    val PARALLEL_SAFE_TOOLS: Set<String> = setOf(
        "memory_search",
        "memory_list",
        "web_deep_research",
        "compute_engine",
        "task_report_query",
        "read_screen_text",
        "device_info",
        "app_list",
        "tool_exec",
        "knowledge_search",
        "swarm_parallel",
    )

    fun isParallelSafeTool(toolName: String): Boolean = toolName.lowercase() in PARALLEL_SAFE_TOOLS

    /** Shared lock-free Swarm Blackboard for cross-worker evidence sharing within a task run. */
    class SwarmBlackboard {
        private val entries = ConcurrentHashMap<String, String>()

        fun put(key: String, value: String) {
            if (key.isNotBlank() && value.isNotBlank()) {
                entries[key.trim().take(64)] = value.trim().take(4_000)
            }
        }

        fun get(key: String): String? = entries[key.trim()]

        fun snapshot(): Map<String, String> = entries.toMap()

        fun clear() = entries.clear()
    }

    data class ParallelBatchItem<T>(
        val index: Int,
        val id: String,
        val label: String,
        val result: T,
        val durationMs: Long,
        val preempted: Boolean = false,
    )

    data class ParallelBatchOutcome<T>(
        val items: List<ParallelBatchItem<T>>,
        val wallMs: Long,
        val serialSumMs: Long,
        val savedMs: Long,
        val maxConcurrentUsed: Int,
    )

    data class SwarmSubTask(
        val id: String,
        val action: String, // web_research | memory_search | app_playbook | compute | report_query | mcp_call
        val label: String,
        val target: String = "",
        val query: String = "",
        val expr: String = "",
    )

    data class SwarmSubTaskResult(
        val id: String,
        val action: String,
        val label: String,
        val ok: Boolean,
        val output: String,
        val durationMs: Long,
    )

    data class SwarmFanOutOutcome(
        val results: List<SwarmSubTaskResult>,
        val wallMs: Long,
        val serialSumMs: Long,
        val savedMs: Long,
        val workerCount: Int,
    ) {
        fun formatReport(): String = buildString {
            val okCount = results.count { it.ok }
            appendLine("⚡ [Swarm 蜂群并行核 · ${workerCount} 路并行完成 $okCount/${results.size} 项 · 实耗 ${wallMs}ms (各项累计 ${serialSumMs}ms，估算节省 ${savedMs}ms)]")
            results.forEachIndexed { i, r ->
                val icon = if (r.ok) "✓" else "✗"
                appendLine("${i + 1}. [$icon ${r.label} · ${r.durationMs}ms]")
                appendLine(r.output.trim().take(1_200))
            }
        }.trim()
    }

    private val activeCoreCounts = ConcurrentHashMap<EngineeringCore, AtomicInteger>()
    private val activeWorkersCount = AtomicInteger(0)
    private val totalParallelBatches = AtomicLong(0L)
    private val totalFanOutTasks = AtomicLong(0L)
    private val totalWallTimeSavedMs = AtomicLong(0L)

    /** Optional app-level override dispatcher (wired to Android ADPF multi-core Swarm pool). */
    @Volatile
    var swarmDispatcher: CoroutineDispatcher = Dispatchers.IO

    fun <T> withCoreActive(core: EngineeringCore, block: () -> T): T {
        val c = activeCoreCounts.computeIfAbsent(core) { AtomicInteger(0) }
        c.incrementAndGet()
        return try {
            block()
        } finally {
            c.decrementAndGet()
        }
    }

    suspend fun <T> withCoreActiveSuspend(core: EngineeringCore, block: suspend () -> T): T {
        val c = activeCoreCounts.computeIfAbsent(core) { AtomicInteger(0) }
        c.incrementAndGet()
        return try {
            block()
        } finally {
            c.decrementAndGet()
        }
    }

    fun recordExternalParallelSavings(savedMs: Long, workersUsed: Int = 2) {
        if (savedMs > 0L) {
            totalWallTimeSavedMs.addAndGet(savedMs)
            totalParallelBatches.incrementAndGet()
        }
    }

    fun telemetry(): SwarmTelemetrySnapshot {
        val active = activeCoreCounts.entries
            .filter { it.value.get() > 0 }
            .map { it.key }
            .toSet()
        return SwarmTelemetrySnapshot(
            activeCores = active,
            activeWorkers = activeWorkersCount.get().coerceAtLeast(0),
            totalParallelBatches = totalParallelBatches.get(),
            totalFanOutTasks = totalFanOutTasks.get(),
            totalWallTimeSavedMs = totalWallTimeSavedMs.get(),
            cpuCoreCount = Runtime.getRuntime().availableProcessors().coerceAtLeast(2),
        )
    }

    fun resetTelemetryForTest() {
        activeCoreCounts.clear()
        activeWorkersCount.set(0)
        totalParallelBatches.set(0L)
        totalFanOutTasks.set(0L)
        totalWallTimeSavedMs.set(0L)
    }

    /**
     * Overlaps 2 independent perception/compute pipelines concurrently across multi-core dispatchers
     * and records real wall-clock savings (`tA + tB - wallMs`).
     */
    suspend fun <A, B> fuseParallel2(
        core: EngineeringCore = EngineeringCore.PERCEPTION_CORE,
        dispatcherA: CoroutineDispatcher = swarmDispatcher,
        dispatcherB: CoroutineDispatcher = swarmDispatcher,
        blockA: suspend () -> A,
        blockB: suspend () -> B,
    ): Pair<A, B> = withCoreActiveSuspend(core) {
        val tWall0 = System.nanoTime()
        var durA = 0L
        var durB = 0L
        coroutineScope {
            val dA = async(dispatcherA) {
                val t0 = System.nanoTime()
                blockA().also { durA = (System.nanoTime() - t0) / 1_000_000L }
            }
            val dB = async(dispatcherB) {
                val t0 = System.nanoTime()
                blockB().also { durB = (System.nanoTime() - t0) / 1_000_000L }
            }
            val a = dA.await()
            val b = dB.await()
            val wallMs = ((System.nanoTime() - tWall0) / 1_000_000L).coerceAtLeast(0L)
            val saved = (durA + durB - wallMs).coerceAtLeast(0L)
            if (saved > 0L) recordExternalParallelSavings(saved, workersUsed = 2)
            a to b
        }
    }

    /**
     * Executes a contiguous batch of independent read-only operations concurrently across bounded
     * Swarm workers, preserving exact deterministic order matching the input list and respecting
     * live user steer preemption.
     */
    suspend fun <I, R> executeParallelBatch(
        inputs: List<I>,
        idOf: (I) -> String,
        labelOf: (I) -> String,
        maxConcurrency: Int = 4,
        perItemTimeoutMs: Long = 25_000L,
        isPreempted: () -> Boolean = { false },
        onPreemptedResult: (I) -> R,
        onErrorResult: (I, Throwable) -> R,
        executor: suspend (I) -> R,
    ): ParallelBatchOutcome<R> = withCoreActiveSuspend(EngineeringCore.SWARM_WORKER_CORE) {
        if (inputs.isEmpty()) {
            return@withCoreActiveSuspend ParallelBatchOutcome(emptyList(), 0L, 0L, 0L, 0)
        }
        val cap = maxConcurrency.coerceIn(1, 6).coerceAtMost(inputs.size)
        val sem = Semaphore(cap)
        val tWall0 = System.nanoTime()
        val items = withContext(swarmDispatcher) {
            coroutineScope {
                inputs.mapIndexed { idx, input ->
                    async {
                        if (isPreempted()) {
                            return@async ParallelBatchItem(
                                index = idx,
                                id = idOf(input),
                                label = labelOf(input),
                                result = onPreemptedResult(input),
                                durationMs = 0L,
                                preempted = true,
                            )
                        }
                        sem.withPermit {
                            if (isPreempted()) {
                                return@withPermit ParallelBatchItem(
                                    index = idx,
                                    id = idOf(input),
                                    label = labelOf(input),
                                    result = onPreemptedResult(input),
                                    durationMs = 0L,
                                    preempted = true,
                                )
                            }
                            activeWorkersCount.incrementAndGet()
                            val t0 = System.nanoTime()
                            try {
                                val res = withTimeoutOrNull(perItemTimeoutMs) { executor(input) }
                                    ?: onErrorResult(input, IllegalStateException("Swarm worker timeout after ${perItemTimeoutMs}ms"))
                                val dur = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
                                ParallelBatchItem(idx, idOf(input), labelOf(input), res, dur)
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (t: Throwable) {
                                val dur = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
                                ParallelBatchItem(idx, idOf(input), labelOf(input), onErrorResult(input, t), dur)
                            } finally {
                                activeWorkersCount.decrementAndGet()
                            }
                        }
                    }
                }.awaitAll().sortedBy { it.index }
            }
        }
        val wallMs = ((System.nanoTime() - tWall0) / 1_000_000L).coerceAtLeast(1L)
        val serialSumMs = items.sumOf { it.durationMs }
        val savedMs = (serialSumMs - wallMs).coerceAtLeast(0L)
        if (inputs.size >= 2) {
            totalParallelBatches.incrementAndGet()
            totalWallTimeSavedMs.addAndGet(savedMs)
        }
        ParallelBatchOutcome(
            items = items,
            wallMs = wallMs,
            serialSumMs = serialSumMs,
            savedMs = savedMs,
            maxConcurrentUsed = cap,
        )
    }

    /**
     * First-class Swarm Fan-Out Executor powering `swarm_parallel`: spawns up to [maxWorkers]
     * concurrent worker coroutines across independent sub-tasks, persists outputs into [blackboard],
     * and returns a fused speedup report.
     */
    suspend fun executeSwarmFanOut(
        tasks: List<SwarmSubTask>,
        blackboard: SwarmBlackboard = SwarmBlackboard(),
        maxWorkers: Int = 4,
        perTaskTimeoutMs: Long = 22_000L,
        isPreempted: () -> Boolean = { false },
        runner: suspend (SwarmSubTask) -> Pair<Boolean, String>,
    ): SwarmFanOutOutcome {
        require(tasks.size <= 128) { "Too many subtasks; split into groups of at most 128" }
        val bounded = tasks.toList()
        if (bounded.isEmpty()) {
            return SwarmFanOutOutcome(emptyList(), 0L, 0L, 0L, 0)
        }
        totalFanOutTasks.addAndGet(bounded.size.toLong())
        val batch = executeParallelBatch(
            inputs = bounded,
            idOf = { it.id },
            labelOf = { it.label },
            maxConcurrency = maxWorkers,
            perItemTimeoutMs = perTaskTimeoutMs,
            isPreempted = isPreempted,
            onPreemptedResult = { false to "已因用户新指令提前让位停止" },
            onErrorResult = { _, err -> false to "工兵执行异常：${err.message?.take(120) ?: err.javaClass.simpleName}" },
            executor = { sub ->
                val (ok, out) = runner(sub)
                if (ok && out.isNotBlank()) {
                    blackboard.put("swarm:${sub.id}:${sub.label}", out)
                }
                ok to out
            },
        )
        val results = batch.items.mapIndexed { i, item ->
            val src = bounded[i]
            SwarmSubTaskResult(
                id = src.id,
                action = src.action,
                label = src.label,
                ok = item.result.first,
                output = item.result.second,
                durationMs = item.durationMs,
            )
        }
        return SwarmFanOutOutcome(
            results = results,
            wallMs = batch.wallMs,
            serialSumMs = batch.serialSumMs,
            savedMs = batch.savedMs,
            workerCount = batch.maxConcurrentUsed,
        )
    }

    data class ShardedModelItemResult<T>(
        val index: Int,
        val assignedModel: String,
        val value: T,
        val durationMs: Long,
    )

    data class ShardedModelOutcome<T>(
        val items: List<ShardedModelItemResult<T>>,
        val wallMs: Long,
        val serialSumMs: Long,
        val savedMs: Long,
        val totalModelCalls: Int,
    )

    /**
     * **Zero-Extra-Token Multi-Model Sharded Parallel Dispatcher**:
     * Distributes `N` independent sub-tasks across [availableModels] in round-robin parallel lanes
     * (each sub-task runs on EXACTLY ONE model — NEVER duplicates a prompt across models -> 1.0×
     * token consumption, 0% wasted tokens, while achieving up to N× wall-clock speedup and avoiding
     * single-provider RPM/TPM bottlenecks!).
     */
    suspend fun <I, T> dispatchShardedAcrossModels(
        inputs: List<I>,
        availableModels: List<String>,
        maxConcurrency: Int = 4,
        callModel: suspend (input: I, assignedModel: String) -> T,
    ): ShardedModelOutcome<T> = withCoreActiveSuspend(EngineeringCore.SWARM_WORKER_CORE) {
        if (inputs.isEmpty()) {
            return@withCoreActiveSuspend ShardedModelOutcome(emptyList(), 0L, 0L, 0L, 0)
        }
        val cleanModels = availableModels.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            .ifEmpty { listOf("default") }
        val cap = maxConcurrency.coerceIn(1, 6).coerceAtMost(inputs.size)
        val sem = Semaphore(cap)
        val tWall0 = System.nanoTime()
        val results = withContext(swarmDispatcher) {
            coroutineScope {
                inputs.mapIndexed { idx, input ->
                    val assigned = cleanModels[idx % cleanModels.size]
                    async {
                        sem.withPermit {
                            activeWorkersCount.incrementAndGet()
                            val t0 = System.nanoTime()
                            try {
                                val v = callModel(input, assigned)
                                val dur = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
                                ShardedModelItemResult(idx, assigned, v, dur)
                            } finally {
                                activeWorkersCount.decrementAndGet()
                            }
                        }
                    }
                }.awaitAll().sortedBy { it.index }
            }
        }
        val wallMs = ((System.nanoTime() - tWall0) / 1_000_000L).coerceAtLeast(1L)
        val serialSumMs = results.sumOf { it.durationMs }
        val savedMs = (serialSumMs - wallMs).coerceAtLeast(0L)
        if (inputs.size >= 2 && savedMs > 0L) {
            recordExternalParallelSavings(savedMs, workersUsed = cap)
        }
        ShardedModelOutcome(
            items = results,
            wallMs = wallMs,
            serialSumMs = serialSumMs,
            savedMs = savedMs,
            totalModelCalls = results.size, // Strictly == inputs.size (0% duplicate token overhead!)
        )
    }
}
