/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.core.frontier

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.pow

/**
 * Empirical, bounded UI transition graph. The Android owner supplies encrypted per-account
 * persistence via [changed]; the optional file is for standalone clients. The graph has no driver.
 */
class SolWorldModelEngine(
    private val storeFile: File? = null,
    private val now: () -> Long = System::currentTimeMillis,
    private val changed: () -> Unit = {},
) {
    @Serializable
    data class TransitionEdge(
        val fromState: String, val actionSig: String, val toState: String,
        val successes: Int = 0, val failures: Int = 0, val avgLatencyMs: Long = 0,
        val lastSeenMs: Long = 0, val misses: Int = 0,
        val predictions: Int = 0, val hits: Int = 0,
        val destinations: Map<String, Int> = emptyMap(),
    ) {
        val totalTrials get() = successes + failures
        val successProb get() = (successes + 1f) / (totalTrials + 2f)
        val stable get() = misses == 0 && successes >= 3 && successProb >= .72f &&
            toState != fromState && (destinations[toState] ?: 0) * 4 >= successes * 3
    }

    @Serializable
    private data class StoreBlob(
        val version: Int = 2,
        val edges: List<TransitionEdge> = emptyList(),
        val enabled: Boolean = true,
    )

    data class Prediction(
        val actionSig: String, val predictedSuccessProb: Float, val expectedNextState: String,
        val riskFlag: String, val priorTrials: Int, val coolingDown: Boolean = false,
    )
    data class Snapshot(
        val totalTransitions: Long = 0, val uniqueStates: Int = 0,
        val uniqueEdges: Int = 0, val avgSuccessPct: Int = 0, val enabled: Boolean = true,
        val predictions: Long = 0, val hits: Long = 0, val skills: Int = 0,
        val recent: List<TransitionEdge> = emptyList(),
    )
    data class ShadowPath(
        val startState: String, val steps: List<Prediction>, val score: Double,
        val cycle: Boolean, val complete: Boolean,
    )

    /** Frozen before dispatch: simultaneous displays must not score against a later observation. */
    class Attempt internal constructor(
        internal val owner: SolWorldModelEngine, internal val generation: Long,
        internal val from: String, val prediction: Prediction,
    ) {
        internal val consumed = AtomicBoolean()
        internal val started = System.nanoTime()
    }

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val edges = LinkedHashMap<String, TransitionEdge>()
    private var generation = 0L
    private var enabled = true
    private val status = MutableStateFlow(Snapshot())
    val snapshot = status.asStateFlow()

    init { if (storeFile != null) loadStandalone(storeFile) }

    @Synchronized fun begin(fromState: String, actionSig: String): Attempt? {
        val from = normalizeState(fromState)
        val action = normalizeAction(actionSig)
        if (!enabled || from.isEmpty() || action.isEmpty()) return null
        return Attempt(this, generation, from, predictAction(from, action))
    }

    fun recordTransition(fromState: String, actionSig: String, toState: String, succeeded: Boolean, latencyMs: Long = 220L) {
        begin(fromState, actionSig)?.let { observe(it, toState, succeeded, latencyMs) }
    }

    @Synchronized fun observe(
        attempt: Attempt, toState: String, succeeded: Boolean,
        latencyMs: Long = (System.nanoTime() - attempt.started) / 1_000_000L,
    ) {
        if (!enabled || attempt.owner !== this || attempt.generation != generation ||
            !attempt.consumed.compareAndSet(false, true)) return
        val to = normalizeState(toState)
        if (succeeded && to.isBlank()) return
        val prediction = attempt.prediction
        val timestamp = now()
        val key = attempt.from + "|" + prediction.actionSig
        val edge = edges.remove(key)?.takeIf { it.fresh(timestamp) }
            ?: TransitionEdge(attempt.from, prediction.actionSig, to)
        // Abstain on cold starts and ties. Success predictions require the actual destination,
        // not merely an acknowledgement from the input API.
        val scored = prediction.priorTrials > 0 && prediction.predictedSuccessProb != .5f
        val hit = if (prediction.predictedSuccessProb > .5f) succeeded && prediction.expectedNextState == to else !succeeded
        val counts = edge.destinations.toMutableMap()
        if (succeeded) {
            counts[to] = (counts[to] ?: 0) + 1
            if (counts.size > 8) counts.remove(counts.minBy { it.value }.key)
        }
        val weight = edge.totalTrials.toLong()
        edges[key] = edge.copy(
            toState = counts.maxByOrNull { it.value }?.key ?: to,
            successes = edge.successes + if (succeeded) 1 else 0,
            failures = edge.failures + if (succeeded) 0 else 1,
            avgLatencyMs = (edge.avgLatencyMs * weight + latencyMs.coerceIn(1, 300_000)) / (weight + 1),
            lastSeenMs = timestamp,
            misses = if (succeeded) 0 else if (timestamp - edge.lastSeenMs in 0..COOLDOWN) edge.misses + 1 else 1,
            predictions = edge.predictions + if (scored) 1 else 0,
            hits = edge.hits + if (scored && hit) 1 else 0,
            destinations = counts,
        )
        if (edges.size > MAX_EDGES) edges.remove(edges.keys.first())
        save()
    }

    private fun TransitionEdge.fresh(at: Long) = at - lastSeenMs in 0..MAX_AGE

    @Synchronized fun predictAction(fromState: String, actionSig: String): Prediction {
        val from = normalizeState(fromState)
        val action = normalizeAction(actionSig)
        val timestamp = now()
        val edge = edges["$from|$action"]?.takeIf { enabled && it.fresh(timestamp) }
            ?: return Prediction(action, .5f, "", "EXPLORE", 0)
        val flag = when {
            edge.totalTrials >= 2 && edge.toState == from && edge.successProb < .45f -> "LOOP_LIKELY"
            edge.totalTrials >= 2 && edge.successProb < .35f -> "KNOWN_DEAD_END"
            edge.stable -> "HIGH_CONFIDENCE"
            else -> "EXPLORE"
        }
        return Prediction(action, edge.successProb, edge.toState.takeIf { edge.successes > 0 }.orEmpty(),
            flag, edge.totalTrials, edge.misses >= 2 && timestamp - edge.lastSeenMs <= COOLDOWN)
    }

    /** Compare compatible historical start pages, never splice past an unknown or cyclic step. */
    @Synchronized fun preview(scope: String, actions: List<String>, limit: Int = 3): List<ShadowPath> {
        if (!enabled || !SCOPE.matches(scope) || actions.size !in 1..12) return emptyList()
        val first = normalizeAction(actions.first())
        val timestamp = now()
        return edges.values.asSequence().filter {
            it.fromState.startsWith("s:$scope:") && it.actionSig == first && it.fresh(timestamp)
        }.map { rollout(it.fromState, actions, .92) }
            .sortedWith(compareByDescending<ShadowPath> { it.complete }.thenByDescending { it.score })
            .take(limit.coerceIn(1, 6)).toList()
    }

    @Synchronized fun simulatePlanValue(startState: String, plannedActions: List<String>, gamma: Double = .92): Double =
        if (enabled) rollout(normalizeState(startState), plannedActions.take(12), gamma).score else 0.0

    private fun rollout(start: String, actions: List<String>, gamma: Double): ShadowPath {
        val visited = hashSetOf(start)
        val steps = mutableListOf<Prediction>()
        var current = start
        var score = 0.0
        var probability = 1.0
        for ((index, action) in actions.withIndex()) {
            val prediction = predictAction(current, action)
            steps += prediction
            if (prediction.priorTrials == 0) return ShadowPath(start, steps, score, false, false)
            current = prediction.expectedNextState
            val cycle = current.isNotEmpty() && !visited.add(current)
            val stop = cycle || current.isBlank() || prediction.coolingDown ||
                prediction.riskFlag in setOf("LOOP_LIKELY", "KNOWN_DEAD_END")
            val reward = if (stop) -1.0 else prediction.predictedSuccessProb.toDouble()
            score += gamma.pow(index) * probability * reward
            if (stop) return ShadowPath(start, steps, score, cycle, false)
            probability *= prediction.predictedSuccessProb
        }
        return ShadowPath(start, steps, score, false, true)
    }

    @Synchronized fun formatScreenPriors(currentState: String, limit: Int = 4): String {
        if (!enabled) return ""
        val from = normalizeState(currentState)
        val timestamp = now()
        val lines = edges.values.filter { it.fromState == from && it.fresh(timestamp) }
            .sortedByDescending { it.totalTrials }.take(limit.coerceIn(1, 8)).map {
                val tag = when {
                    it.stable -> "高成功"
                    it.successProb < .38f -> "易失败"
                    else -> "待核验"
                }
                "$tag · ${it.actionSig.substringBefore('#')} · ${it.successes}/${it.totalTrials}"
            }
        return if (lines.isEmpty()) "" else lines.joinToString("\n", prefix = "[本页历史，仅供参考，须实时核验]\n")
    }

    @Synchronized fun setEnabled(value: Boolean) {
        if (enabled == value) return
        generation++
        enabled = value
        save()
    }

    @Synchronized fun clear() {
        generation++
        edges.clear()
        save()
    }

    @Synchronized fun encode(): String = json.encodeToString(StoreBlob(edges = edges.values.toList(), enabled = enabled))

    @Synchronized fun restore(encoded: String) {
        val blob = json.decodeFromString<StoreBlob>(encoded)
        require(blob.version in 1..2)
        generation++
        enabled = blob.enabled
        edges.clear()
        val timestamp = now()
        for (e in blob.edges.takeLast(MAX_EDGES)) {
            if (!e.fresh(timestamp) || e.successes !in 0..100_000_000 || e.failures !in 0..100_000_000 ||
                e.totalTrials == 0 || e.hits !in 0..e.predictions || e.predictions > e.totalTrials ||
                e.misses !in 0..e.failures || e.avgLatencyMs !in 0..300_000) continue
            val from = normalizeState(e.fromState)
            val action = normalizeAction(e.actionSig)
            val to = normalizeState(e.toState)
            if (from.isEmpty() || action.isEmpty() || e.successes > 0 && to.isEmpty()) continue
            val counts = if (blob.version == 1 && e.successes > 0) mapOf(to to e.successes)
                else e.destinations.filter { (k, v) -> STATE.matches(k) && v in 1..e.successes }.entries.take(8)
                    .associate { it.key to it.value }
            edges["$from|$action"] = e.copy(fromState = from, actionSig = action, toState = to, destinations = counts)
        }
        publish()
    }

    private fun publish() {
        val timestamp = now()
        edges.entries.removeAll { !it.value.fresh(timestamp) }
        val all = edges.values
        val total = all.sumOf { it.totalTrials.toLong() }
        val states = all.flatMapTo(hashSetOf()) { listOf(it.fromState, it.toState) }
        states.remove("")
        status.value = Snapshot(
            totalTransitions = total,
            uniqueStates = states.size,
            uniqueEdges = all.size,
            avgSuccessPct = if (total == 0L) 0 else (all.sumOf { it.successes.toLong() } * 100 / total).toInt(),
            enabled = enabled, predictions = all.sumOf { it.predictions.toLong() }, hits = all.sumOf { it.hits.toLong() },
            skills = all.count { it.stable }, recent = all.toList().takeLast(8).asReversed(),
        )
    }

    private fun loadStandalone(file: File) {
        // Replace old unscoped records with opaque tokens, including restored backup contents.
        for (candidate in listOf(file, File("$file.bak"), File("$file.tmp"))) {
            if (!candidate.isFile || candidate.length() > 4_000_000) continue
            if (runCatching { restore(candidate.readText()) }.isSuccess) {
                persist(file)
                return
            }
        }
    }

    private fun save() {
        publish()
        if (storeFile != null) persist(storeFile)
        changed()
    }

    private fun persist(file: File) {
        val tmp = File("$file.tmp")
        runCatching {
            file.parentFile?.mkdirs()
            FileOutputStream(tmp).use { it.write(encode().encodeToByteArray()); it.fd.sync() }
            runCatching { Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING) }
                .getOrElse { Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING) }
            File("$file.bak").delete()
        }
    }

    companion object {
        private const val MAX_EDGES = 600
        private const val MAX_AGE = 30L * 86_400_000L
        private const val COOLDOWN = 5L * 60_000L
        private val SCOPE = Regex("[0-9a-f]{24}")
        private val STATE = Regex("s:[0-9a-f]{24}:[0-9a-f]{24}")
        private val ACTION = Regex("(press|search|up|down|back|action)#[0-9a-f]{24}")
        private val TYPES = setOf("press", "search", "up", "down", "back")

        fun scope(packageName: String, version: String) = digest("$packageName|$version")
        fun page(scope: String, layout: String): String = "s:$scope:${digest(layout)}"

        private fun normalizeState(raw: String): String = when {
            raw.isBlank() -> ""
            STATE.matches(raw) -> raw
            else -> page(digest("standalone"), raw.trim())
        }

        private fun normalizeAction(raw: String): String {
            if (raw.isBlank()) return ""
            if (ACTION.matches(raw)) return raw
            val type = raw.substringBefore(':').takeIf { it in TYPES } ?: "action"
            return "$type#${digest(raw)}"
        }

        private fun digest(raw: String): String {
            val bytes = MessageDigest.getInstance("SHA-256").digest(raw.encodeToByteArray())
            val hex = "0123456789abcdef"
            return CharArray(24) { index ->
                val b = bytes[index / 2].toInt()
                hex[(if (index % 2 == 0) b ushr 4 else b) and 15]
            }.concatToString()
        }
    }
}
