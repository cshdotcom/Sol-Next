/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
 */

package ai.sol.next.core.frontier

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
import kotlin.math.pow

/**
 * On-Device Probabilistic World Model & Bellman Action Rollout Simulator.
 *
 * Inspired by Google DeepMind DreamerV3 & Research World Models (RWM):
 *  - Learns empirical `(stateKey, actionSignature) -> TransitionStats` from every live UI step.
 *  - Predicts success probability, expected next package/screen, and dead-end/loop risk BEFORE
 *    the agent taps the physical screen.
 *  - Supports multi-step discounted Bellman rollout scoring (`γ = 0.92`) to rank candidate paths!
 */
class SolWorldModelEngine(
    private val storeFile: File,
) {
    @Serializable
    data class TransitionEdge(
        val fromState: String,
        val actionSig: String,
        val toState: String,
        val successes: Int = 0,
        val failures: Int = 0,
        val avgLatencyMs: Long = 220L,
        val lastSeenMs: Long = System.currentTimeMillis(),
    ) {
        val totalTrials: Int get() = successes + failures
        val successProb: Float get() = (successes + 1.0f) / (totalTrials + 2.0f) // Laplace smoothed
    }

    @Serializable
    private data class StoreBlob(
        val version: Int = 1,
        val totalTransitions: Long = 0L,
        val edges: List<TransitionEdge> = emptyList(),
    )

    data class Prediction(
        val actionSig: String,
        val predictedSuccessProb: Float,
        val expectedNextState: String,
        val riskFlag: String, // HIGH_CONFIDENCE | EXPLORE | KNOWN_DEAD_END | LOOP_LIKELY
        val priorTrials: Int,
    )

    data class Snapshot(
        val totalTransitions: Long = 0L,
        val uniqueStates: Int = 0,
        val uniqueEdges: Int = 0,
        val avgSuccessPct: Int = 0,
    )

    private val lock = Any()
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; prettyPrint = false }
    private val edges = LinkedHashMap<String, TransitionEdge>()
    private var totalTransitions = 0L
    private val _snapshot = MutableStateFlow(Snapshot())
    val snapshot: StateFlow<Snapshot> = _snapshot.asStateFlow()

    init {
        loadFromDisk()
    }

    fun recordTransition(
        fromState: String,
        actionSig: String,
        toState: String,
        succeeded: Boolean,
        latencyMs: Long = 220L,
    ) {
        val cleanFrom = normalizeState(fromState)
        val cleanAct = actionSig.trim().take(64)
        val cleanTo = normalizeState(toState)
        if (cleanFrom.isEmpty() || cleanAct.isEmpty()) return

        synchronized(lock) {
            totalTransitions++
            val key = "$cleanFrom||$cleanAct"
            val prev = edges[key]
            val next = if (prev != null) {
                val n = prev.totalTrials + 1
                val avgLat = ((prev.avgLatencyMs * prev.totalTrials) + latencyMs.coerceAtLeast(1L)) / n
                prev.copy(
                    toState = if (succeeded && cleanTo.isNotEmpty()) cleanTo else prev.toState,
                    successes = prev.successes + if (succeeded) 1 else 0,
                    failures = prev.failures + if (succeeded) 0 else 1,
                    avgLatencyMs = avgLat,
                    lastSeenMs = System.currentTimeMillis(),
                )
            } else {
                TransitionEdge(
                    fromState = cleanFrom,
                    actionSig = cleanAct,
                    toState = cleanTo,
                    successes = if (succeeded) 1 else 0,
                    failures = if (succeeded) 0 else 1,
                    avgLatencyMs = latencyMs.coerceAtLeast(1L),
                    lastSeenMs = System.currentTimeMillis(),
                )
            }
            edges.remove(key)
            edges[key] = next
            while (edges.size > MAX_EDGES) {
                val oldest = edges.keys.firstOrNull() ?: break
                edges.remove(oldest)
            }
            persistLocked()
            publishLocked()
        }
    }

    fun predictAction(fromState: String, actionSig: String): Prediction = synchronized(lock) {
        val cleanFrom = normalizeState(fromState)
        val cleanAct = actionSig.trim().take(64)
        val edge = edges["$cleanFrom||$cleanAct"]
            ?: return Prediction(cleanAct, 0.55f, "", "EXPLORE", 0)
        val prob = edge.successProb
        val flag = when {
            edge.totalTrials >= 2 && edge.toState == cleanFrom && prob < 0.45f -> "LOOP_LIKELY"
            edge.totalTrials >= 2 && prob < 0.35f -> "KNOWN_DEAD_END"
            prob >= 0.72f -> "HIGH_CONFIDENCE"
            else -> "EXPLORE"
        }
        Prediction(
            actionSig = cleanAct,
            predictedSuccessProb = prob,
            expectedNextState = edge.toState,
            riskFlag = flag,
            priorTrials = edge.totalTrials,
        )
    }

    /** Multi-step discounted Bellman rollout scoring (`γ = 0.92`) with cycle detection for candidate plans. */
    fun simulatePlanValue(startState: String, plannedActions: List<String>, gamma: Double = 0.92): Double = synchronized(lock) {
        if (plannedActions.isEmpty()) return 0.0
        var cur = normalizeState(startState)
        val visited = HashSet<String>(plannedActions.size + 1).apply { if (cur.isNotEmpty()) add(cur) }
        var cumulativeProb = 1.0
        var value = 0.0
        plannedActions.forEachIndexed { idx, act ->
            val pred = predictAction(cur, act)
            val revisitsState = pred.expectedNextState.isNotEmpty() && pred.expectedNextState in visited
            val stepReward = when {
                pred.riskFlag == "LOOP_LIKELY" -> -0.8
                pred.riskFlag == "KNOWN_DEAD_END" -> -0.6
                revisitsState && pred.priorTrials >= 1 -> -0.35
                pred.riskFlag == "HIGH_CONFIDENCE" -> 1.0
                else -> 0.45
            }
            cumulativeProb *= pred.predictedSuccessProb.toDouble()
            value += gamma.pow(idx.toDouble()) * cumulativeProb * stepReward
            if (pred.expectedNextState.isNotEmpty()) {
                cur = pred.expectedNextState
                visited += cur
            }
        }
        value
    }

    /** Formats a high-signal world-model hint for the current screen, surfacing both proven hits and known traps. */
    fun formatScreenPriors(currentState: String, limit: Int = 4): String = synchronized(lock) {
        val clean = normalizeState(currentState)
        if (clean.isEmpty()) return ""
        val now = System.currentTimeMillis()
        val matching = edges.values
            .filter { it.fromState == clean && it.totalTrials >= 1 && (now - it.lastSeenMs) <= MAX_EDGE_AGE_MS }
            .sortedWith(
                compareByDescending<TransitionEdge> { e ->
                    val pct = (e.successProb * 100).toInt()
                    if (pct < 38 || pct >= 72) 1 else 0
                }.thenByDescending { it.totalTrials },
            )
            .take(limit.coerceIn(1, 8))
        if (matching.isEmpty()) return ""
        buildString {
            append("[World Model 历史先验 · 预测本页动作成功率]\n")
            matching.forEach { e ->
                val pct = (e.successProb * 100).toInt()
                val tag = if (pct < 38) "⚠️易失败" else if (pct >= 72) "✓高成功" else "可试"
                append("- ").append(e.actionSig).append(" -> ").append(pct).append("% (").append(tag).append(")\n")
            }
        }.trim()
    }

    fun clear() {
        synchronized(lock) {
            edges.clear()
            totalTransitions = 0L
            persistLocked()
            publishLocked()
        }
    }

    private fun loadFromDisk() {
        synchronized(lock) {
            val candidates = listOf(
                storeFile,
                File(storeFile.parentFile, "${storeFile.name}.bak"),
                File(storeFile.parentFile, "${storeFile.name}.tmp"),
            )
            var blob: StoreBlob? = null
            for (cand in candidates) {
                if (!cand.isFile) continue
                blob = runCatching { json.decodeFromString<StoreBlob>(cand.readText(Charsets.UTF_8)) }.getOrNull()
                if (blob != null) break
            }
            if (blob != null) {
                val now = System.currentTimeMillis()
                totalTransitions = blob.totalTransitions
                edges.clear()
                blob.edges
                    .filter { (now - it.lastSeenMs) <= MAX_EDGE_AGE_MS }
                    .take(MAX_EDGES)
                    .forEach { e -> edges["${e.fromState}||${e.actionSig}"] = e }
                publishLocked()
            }
        }
    }

    private fun persistLocked() {
        runCatching {
            storeFile.parentFile?.mkdirs()
            val payload = json.encodeToString(
                StoreBlob(totalTransitions = totalTransitions, edges = edges.values.toList()),
            ).toByteArray(Charsets.UTF_8)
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

    private fun publishLocked() {
        val states = edges.values.flatMapTo(HashSet()) { listOf(it.fromState, it.toState) }.filter { it.isNotEmpty() }
        val avgPct = if (edges.isEmpty()) 0 else (edges.values.map { it.successProb }.average() * 100).toInt()
        _snapshot.value = Snapshot(
            totalTransitions = totalTransitions,
            uniqueStates = states.size,
            uniqueEdges = edges.size,
            avgSuccessPct = avgPct,
        )
    }

    companion object {
        private const val MAX_EDGES = 600
        private const val MAX_EDGE_AGE_MS = 30L * 24L * 60L * 60L * 1000L
        private val WS_REGEX = Regex("\\s+")
        private fun normalizeState(raw: String): String =
            WS_REGEX.replace(raw.trim().lowercase(), "_").take(80)
    }
}
