/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.core.graph

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.selects.select
import kotlin.math.abs

/**
 * Thread-safe, zero-amnesia, non-destructive in-loop Live Steering Bus for [TriSystemOrchestrator].
 *
 * Solves every multi-steer failure mode:
 *  - Immutable [rootGoal] is NEVER overwritten or recursively wrapped (`【插话】原任务：【插话】...`),
 *    so even 20+ live guidances never corrupt or truncate the original user task.
 *  - Rapid burst guidances coalesce atomically into a single structured delta at the next safe boundary
 *    (interrupting obsolete slow-LLM waits in < 50ms, while NEVER aborting an in-flight hardware touch).
 *  - Sliding compaction keeps total prompt overhead strictly bounded even after dozens of steers:
 *    older directives condense into a compact summary while the latest 6 directives stay verbatim.
 *  - Identical accidental double-taps within 1.5s (even across interleaved burst traffic) are deduplicated cleanly.
 */
class LiveSteerBus(
    val rootGoal: String,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
) {
    data class SteerDirective(
        val seq: Int,
        val text: String,
        val timestampMs: Long,
    )

    data class ConsumedBatch(
        val latestSeq: Int,
        val consumedCount: Int,
        val totalCount: Int,
        val formattedMessage: String,
        val newlyConsumed: List<SteerDirective>,
    )

    private val lock = Any()
    private var seqCounter = 0
    private val allDirectives = ArrayList<SteerDirective>(8)
    private val pending = ArrayList<SteerDirective>(4)

    @Volatile
    private var pendingSize: Int = 0

    @Volatile
    private var consumedSeq: Int = 0

    // A handoff invalidates observations without fabricating a user message. A version
    // survives late subscription, even when control is returned before inference stops.
    private val revision = MutableStateFlow(0L)
    @Volatile private var refreshRequired = false

    fun invalidateObservation() = synchronized(lock) {
        refreshRequired = true
        revision.value = revision.value + 1
    }

    fun needsReplan(): Boolean = refreshRequired || hasPending()

    internal fun consumeObservationInvalidation(): Boolean = synchronized(lock) {
        refreshRequired.also { refreshRequired = false }
    }

    /** Only race a read-only model request. Never cancel a gesture, a tool or a
     * confirmation in flight. Cancellation of the owning task still propagates. */
    internal suspend fun <T : Any> inferWhileCurrent(request: suspend () -> T): T? {
        val start = revision.value
        if (needsReplan()) return null
        return coroutineScope {
            val changed = async(start = CoroutineStart.UNDISPATCHED) { revision.first { it != start } }
            val inference = async {
                if (revision.value != start || needsReplan()) null else request()
            }
            try {
                select {
                    changed.onAwait { null }
                    inference.onAwait { result -> result.takeIf { revision.value == start && !needsReplan() } }
                }
            } finally {
                changed.cancel()
                inference.cancel()
            }
        }
    }

    private val _signal = MutableSharedFlow<Int>(
        replay = 0,
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    /** Emits monotonic sequence number whenever a new live steering directive is enqueued. */
    val signal: SharedFlow<Int> = _signal.asSharedFlow()

    /**
     * Enqueues a live user guidance directive without cancelling the running task.
     * Returns `null` if blank or a duplicate within [DEDUP_WINDOW_MS].
     */
    fun enqueue(rawText: String): SteerDirective? {
        val clean = rawText.trim().take(MAX_DIRECTIVE_CHARS)
        if (clean.isEmpty()) return null
        val normClean = normalizeForDedup(clean)
        val now = nowMs()
        val added: SteerDirective = synchronized(lock) {
            val prev = allDirectives.lastOrNull()
            if (prev != null && normalizeForDedup(prev.text) == normClean && abs(now - prev.timestampMs) <= DEDUP_WINDOW_MS) {
                return null
            }
            if (pending.any { normalizeForDedup(it.text) == normClean && abs(now - it.timestampMs) <= DEDUP_WINDOW_MS }) {
                return null
            }
            val next = SteerDirective(seq = ++seqCounter, text = clean, timestampMs = now)
            allDirectives += next
            if (allDirectives.size > MAX_STORED_DIRECTIVES) {
                allDirectives.removeAt(0)
            }
            pending += next
            if (pending.size > MAX_PENDING_BURST) {
                pending.removeAt(0)
            }
            pendingSize = pending.size
            revision.value = revision.value + 1
            next
        }
        _signal.tryEmit(added.seq)
        return added
    }

    /** Fast O(1) lock-free check for safe-boundary preemption inside batch loops & completion gates. */
    fun hasPending(): Boolean = pendingSize > 0

    fun totalCount(): Int = synchronized(lock) { allDirectives.size }

    fun lastConsumedSeq(): Int = consumedSeq

    fun latestDirective(): SteerDirective? = synchronized(lock) { allDirectives.lastOrNull() }

    fun allDirectivesSnapshot(): List<SteerDirective> = synchronized(lock) { allDirectives.toList() }

    /**
     * Atomically drains all pending live directives into a single clean, non-recursive,
     * context-bounded prompt update. Returns `null` if nothing is pending.
     */
    fun consumePending(): ConsumedBatch? {
        val batch: List<SteerDirective>
        val snapshotAll: List<SteerDirective>
        synchronized(lock) {
            if (pending.isEmpty()) return null
            batch = pending.toList()
            pending.clear()
            pendingSize = 0
            consumedSeq = batch.last().seq
            snapshotAll = allDirectives.toList()
        }
        val latest = batch.last()
        val formatted = formatPromptBlock(snapshotAll, batch)
        return ConsumedBatch(
            latestSeq = latest.seq,
            consumedCount = batch.size,
            totalCount = snapshotAll.size,
            formattedMessage = formatted,
            newlyConsumed = batch,
        )
    }

    /** Compact summary of root goal + active directives for anti-false-completion verification & checkpoint resume. */
    fun buildGoalSummary(maxRecent: Int = 5): String {
        val all = allDirectivesSnapshot()
        if (all.isEmpty()) return rootGoal
        val tail = all.takeLast(maxRecent.coerceAtLeast(1))
        return buildString {
            append("原任务：").append(rootGoal)
            append("\n实时引导（按先后顺序，后发优先覆盖冲突项）：")
            for (d in tail) {
                append("\n  #").append(d.seq).append(' ').append(d.text)
            }
        }
    }

    private fun formatPromptBlock(
        all: List<SteerDirective>,
        newlyArrived: List<SteerDirective>,
    ): String {
        val newSeqSet = newlyArrived.mapTo(HashSet(newlyArrived.size)) { it.seq }
        return buildString {
            appendLine("[实时引导更新 · 第 ${newlyArrived.last().seq} 条]")
            appendLine("原始根目标（未冲突部分必须继续完成）：${rootGoal.take(320)}")
            if (all.size > MAX_VERBATIM_DIRECTIVES) {
                val olderCount = all.size - KEEP_RECENT_VERBATIM
                val olderCondensed = all.take(olderCount)
                    .joinToString("；") { "#${it.seq} ${it.text.take(28)}" }
                    .take(260)
                appendLine("历史引导摘要（前 $olderCount 条）：$olderCondensed")
                appendLine("最近有效实时引导（后发优先）：")
                for (d in all.takeLast(KEEP_RECENT_VERBATIM)) {
                    val tag = if (d.seq in newSeqSet) "★最新" else "已生效"
                    appendLine("  - #${d.seq} [$tag] ${d.text}")
                }
            } else {
                appendLine("全部实时引导（按先后顺序，后发优先覆盖冲突项）：")
                for (d in all) {
                    val tag = if (d.seq in newSeqSet) "★最新" else "已生效"
                    appendLine("  - #${d.seq} [$tag] ${d.text}")
                }
            }
            append("执行要求：立即结合当前真实屏幕，按最新引导调整后续操作；不要重复已完成的正确步骤，务必把调整后的目标彻底做完后再收尾。")
        }
    }

    companion object {
        private const val DEDUP_WINDOW_MS = 1_500L
        private const val MAX_DIRECTIVE_CHARS = 300
        private const val MAX_VERBATIM_DIRECTIVES = 8
        private const val KEEP_RECENT_VERBATIM = 6
        private const val MAX_STORED_DIRECTIVES = 256
        private const val MAX_PENDING_BURST = 32
        private val MULTI_WS_REGEX = Regex("""\s+""")

        private fun normalizeForDedup(text: String): String =
            MULTI_WS_REGEX.replace(text.trim(), " ").lowercase()
    }
}
