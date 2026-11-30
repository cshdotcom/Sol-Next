/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
 */

package ai.sol.next.core.net

import java.util.concurrent.ConcurrentHashMap
import kotlin.math.min

/**
 * Adaptive EWMA Latency + Error/429 Circuit Scorer for Built-in Cloud API Routes.
 *
 * Eliminates weak-network & rate-limit tail stalls on standalone built-in API editions:
 * - Tracks per-route EWMA TTFT (`alpha = 0.30`) and consecutive error counts;
 * - Applies exponential backoff cooldown (`12s -> 28s -> 60s`) when a route hits timeout, 429, or 5xx;
 * - Reorders candidate routes dynamically so healthy low-latency endpoints ALWAYS go first while
 *   keeping cooling-down endpoints as last-resort failover rather than dead-ending!
 */
class SolApiCircuitScorer(
    private val nowMsProvider: () -> Long = { System.currentTimeMillis() },
) {
    data class RouteHealth(
        val ewmaTtftMs: Double = 650.0,
        val consecutiveFailures: Int = 0,
        val cooldownUntilMs: Long = 0L,
        val totalSuccess: Int = 0,
        val totalFailure: Int = 0,
    )

    private val stats = ConcurrentHashMap<String, RouteHealth>()

    fun recordSuccess(routeKey: String, ttftMs: Long) {
        val safeTtft = ttftMs.coerceIn(40L, 12_000L).toDouble()
        stats.compute(routeKey) { _, old ->
            if (old == null) {
                RouteHealth(ewmaTtftMs = safeTtft, consecutiveFailures = 0, cooldownUntilMs = 0L, totalSuccess = 1)
            } else {
                val nextEwma = old.ewmaTtftMs * 0.70 + safeTtft * 0.30
                old.copy(
                    ewmaTtftMs = nextEwma,
                    consecutiveFailures = 0,
                    cooldownUntilMs = 0L,
                    totalSuccess = old.totalSuccess + 1,
                )
            }
        }
    }

    fun recordFailure(routeKey: String, isRateLimitOrTimeout: Boolean = false) {
        val now = nowMsProvider()
        stats.compute(routeKey) { _, old ->
            val prev = old ?: RouteHealth()
            val fails = (prev.consecutiveFailures + 1).coerceAtMost(8)
            val baseCooldown = if (isRateLimitOrTimeout) 15_000L else 10_000L
            val backoff = min(60_000L, baseCooldown * (1L shl (fails - 1).coerceAtMost(3)))
            prev.copy(
                ewmaTtftMs = min(12_000.0, prev.ewmaTtftMs + 800.0),
                consecutiveFailures = fails,
                cooldownUntilMs = now + backoff,
                totalFailure = prev.totalFailure + 1,
            )
        }
    }

    /**
     * Orders [candidates] so:
     * 1) Non-cooling routes come before cooling routes;
     * 2) Within non-cooling routes, preserve primary preference unless an alternate route has
     *    materially lower EWMA latency (by >= 450ms);
     * 3) Within cooling routes (fail-open last-resort), prefer the route whose cooldown expires soonest.
     */
    fun <T> prioritize(candidates: List<T>, keyOf: (T) -> String): List<T> {
        if (candidates.size <= 1) return candidates
        val now = nowMsProvider()
        return candidates.withIndex().sortedWith(
            compareBy<IndexedValue<T>>(
                { iv ->
                    val h = stats[keyOf(iv.value)]
                    if (h != null && now < h.cooldownUntilMs) 1 else 0
                },
                { iv ->
                    val h = stats[keyOf(iv.value)]
                    if (h != null && now < h.cooldownUntilMs) h.cooldownUntilMs else 0L
                },
                { iv ->
                    val h = stats[keyOf(iv.value)]
                    // Primary slot gets a 450ms stability bonus so healthy primary stays sticky
                    val base = h?.ewmaTtftMs ?: (650.0 + iv.index * 150.0)
                    val stickyBonus = if (iv.index == 0) -450.0 else 0.0
                    base + stickyBonus
                },
                { iv -> iv.index },
            ),
        ).map { it.value }
    }

    fun recordTtftTimeout(routeKey: String, ttftBudgetMs: Long = 1_500L) {
        recordFailure(routeKey, isRateLimitOrTimeout = true)
    }

    fun isCoolingDown(routeKey: String): Boolean {
        val h = stats[routeKey] ?: return false
        return nowMsProvider() < h.cooldownUntilMs
    }

    /**
     * Soft-resets active cooldowns on network transitions (e.g. Wi-Fi <-> 5G handoff) so routes that
     * failed on the previous dead interface recover immediately while preserving learned EWMA latency.
     */
    fun resetCooldowns() {
        for (key in stats.keys) {
            stats.computeIfPresent(key) { _, old ->
                old.copy(consecutiveFailures = 0, cooldownUntilMs = 0L)
            }
        }
    }

    fun clear() {
        stats.clear()
    }

    /**
     * Selects up to [maxParallel] healthiest endpoints for concurrent Hedged racing:
     * excludes cooling-down routes unless EVERY candidate is cooling (fail-open resilience).
     */
    fun <T> selectHedgeRaceSet(
        candidates: List<T>,
        maxParallel: Int = 3,
        keyOf: (T) -> String,
    ): List<T> {
        val ordered = prioritize(candidates, keyOf)
        if (ordered.size <= 1) return ordered
        val now = nowMsProvider()
        val healthy = ordered.filter { cand ->
            val h = stats[keyOf(cand)]
            h == null || now >= h.cooldownUntilMs
        }
        val pool = if (healthy.isNotEmpty()) healthy else ordered
        return pool.take(maxParallel.coerceIn(1, 3))
    }

    fun snapshot(routeKey: String): RouteHealth? = stats[routeKey]
}
