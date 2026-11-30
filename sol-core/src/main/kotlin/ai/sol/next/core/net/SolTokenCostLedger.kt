/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
 */

package ai.sol.next.core.net

import java.io.File
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Built-in API Hedged Racing Token Cost Accounting Ledger (`三路并发竞速 2~3x 输入成本显式记账`).
 *
 * Tracks winning prompt tokens, hedged extra prompt tokens sent on losing/cancelled parallel
 * branches, completion tokens, hedged wins, and 1.5s TTFT timeout circuit trips so real token
 * amplification (typically 2.0x–3.0x under 3-way hedging) is always observable and auditable!
 */
class SolTokenCostLedger(
    private val backingFile: File? = null,
) {
    @Serializable
    data class Snapshot(
        val totalRequests: Long = 0L,
        val hedgedRaceCount: Long = 0L,
        val hedgedWins: Long = 0L,
        val ttftTimeoutTrips: Long = 0L,
        val primaryPromptTokens: Long = 0L,
        val hedgedExtraPromptTokens: Long = 0L,
        val completionTokens: Long = 0L,
    ) {
        val totalInputTokensBilled: Long get() = primaryPromptTokens + hedgedExtraPromptTokens
        val inputCostMultiplier: Double
            get() = if (primaryPromptTokens <= 0L) 1.0
            else totalInputTokensBilled.toDouble() / primaryPromptTokens.toDouble()
    }

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val lock = Any()
    private val totalRequests = AtomicLong(0L)
    private val hedgedRaceCount = AtomicLong(0L)
    private val hedgedWins = AtomicLong(0L)
    private val ttftTimeoutTrips = AtomicLong(0L)
    private val primaryPromptTokens = AtomicLong(0L)
    private val hedgedExtraPromptTokens = AtomicLong(0L)
    private val completionTokens = AtomicLong(0L)
    private val _snapshotFlow = MutableStateFlow(Snapshot())
    val snapshotFlow: StateFlow<Snapshot> = _snapshotFlow.asStateFlow()

    init {
        load()
        _snapshotFlow.value = snapshot()
    }

    fun recordCall(
        promptTokens: Long,
        completionTokens: Long,
        parallelBranchesLaunched: Int = 1,
        wonBySecondaryBranch: Boolean = false,
        ttftTripsInCall: Int = 0,
    ) {
        val safePrompt = promptTokens.coerceAtLeast(1L)
        val safeComp = completionTokens.coerceAtLeast(0L)
        val branches = parallelBranchesLaunched.coerceAtLeast(1)
        val extraBranches = (branches - 1).coerceAtLeast(0)

        totalRequests.incrementAndGet()
        if (branches >= 2) hedgedRaceCount.incrementAndGet()
        if (wonBySecondaryBranch) hedgedWins.incrementAndGet()
        if (ttftTripsInCall > 0) ttftTimeoutTrips.addAndGet(ttftTripsInCall.toLong())
        primaryPromptTokens.addAndGet(safePrompt)
        if (extraBranches > 0) {
            hedgedExtraPromptTokens.addAndGet(safePrompt * extraBranches)
        }
        this.completionTokens.addAndGet(safeComp)
        _snapshotFlow.value = snapshot()
        persist()
    }

    fun recordTimeoutTrip() {
        ttftTimeoutTrips.incrementAndGet()
        _snapshotFlow.value = snapshot()
        persist()
    }

    fun snapshot(): Snapshot = Snapshot(
        totalRequests = totalRequests.get(),
        hedgedRaceCount = hedgedRaceCount.get(),
        hedgedWins = hedgedWins.get(),
        ttftTimeoutTrips = ttftTimeoutTrips.get(),
        primaryPromptTokens = primaryPromptTokens.get(),
        hedgedExtraPromptTokens = hedgedExtraPromptTokens.get(),
        completionTokens = completionTokens.get(),
    )

    fun formatTelemetryLine(): String {
        val s = snapshot()
        val mult = "%.2f".format(s.inputCostMultiplier)
        return "Hedged竞速=${s.hedgedRaceCount}次(副路胜${s.hedgedWins}) · 1.5s熔断=${s.ttftTimeoutTrips} · 输入Token=${s.totalInputTokensBilled}(${mult}x, 竞速增耗+${s.hedgedExtraPromptTokens}) · 输出=${s.completionTokens}"
    }

    private fun load() {
        val f = backingFile ?: return
        if (!f.isFile) return
        val s = runCatching { json.decodeFromString<Snapshot>(f.readText(Charsets.UTF_8)) }.getOrNull() ?: return
        totalRequests.set(s.totalRequests)
        hedgedRaceCount.set(s.hedgedRaceCount)
        hedgedWins.set(s.hedgedWins)
        ttftTimeoutTrips.set(s.ttftTimeoutTrips)
        primaryPromptTokens.set(s.primaryPromptTokens)
        hedgedExtraPromptTokens.set(s.hedgedExtraPromptTokens)
        completionTokens.set(s.completionTokens)
    }

    private fun persist() {
        val f = backingFile ?: return
        synchronized(lock) {
            runCatching {
                f.parentFile?.mkdirs()
                val tmp = File(f.parentFile, "${f.name}.tmp")
                tmp.writeText(json.encodeToString(snapshot()), Charsets.UTF_8)
                if (!tmp.renameTo(f)) {
                    f.writeText(tmp.readText(Charsets.UTF_8), Charsets.UTF_8)
                    tmp.delete()
                }
            }
        }
    }

    companion object {
        /** Conservative UTF-8 byte-to-token estimate when a provider omits `usage` on SSE or cancelled legs. */
        fun estimatePromptTokens(bodyUtf8Bytes: Int): Long = (bodyUtf8Bytes / 3L).coerceAtLeast(16L)
    }
}
