/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.core.frontier

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import java.net.URI
import java.util.Locale

/** Thread-safe per-turn guard against repeated web calls that can stall a live lookup. */
class SolWebLookupBudget(
    initialSearchAlreadyDone: Boolean = false,
    initialSearchQuery: String = "",
    maxSearchCalls: Int = 3,
    maxFetchCalls: Int = 4,
    private val maxDurationMs: Long = 120_000L,
    private val adaptive: Boolean = false,
    private val nanoTime: () -> Long = System::nanoTime,
) {
    enum class Claim { ALLOWED, DUPLICATE, LIMIT_REACHED, TIME_LIMIT_REACHED }

    companion object {
        private val TRACKING_PARAMS = setOf("fbclid", "gclid", "dclid", "msclkid", "yclid", "mc_cid", "mc_eid")
        private val SEPARATORS = Regex("[^\\p{L}\\p{N}]+")
        private const val NEXT = "复用已有结果，继续其他能完成的步骤。缺少证据的部分请标明未核实。"

        /** Task callers use search/fetch so only time inside those operations counts. */
        fun forTask(
            initialSearchAlreadyDone: Boolean = false,
            initialSearchQuery: String = "",
        ) = SolWebLookupBudget(initialSearchAlreadyDone, initialSearchQuery, adaptive = true)
    }

    private class Calls(val label: String, val limit: Int) {
        val keys = HashSet<String>()
        var count = 0
        var successes = 0
        var failures = 0
        var running = 0
    }

    private val searches = Calls("搜索", maxSearchCalls)
    private val fetches = Calls("网页读取", maxFetchCalls)
    private var active = 0
    private var startedNanos = nanoTime()
    private var spentNanos = 0L

    init {
        if (initialSearchAlreadyDone) {
            searches.count = 1
            normalizeSearchQuery(initialSearchQuery).takeIf { it.isNotBlank() }?.let(searches.keys::add)
        }
    }

    @Synchronized
    fun claimSearch(query: String): Claim = claim(searches, normalizeSearchQuery(query))

    @Synchronized
    fun claimFetch(rawUrl: String): Claim = claim(fetches, normalizeUrl(rawUrl))

    private fun claim(calls: Calls, key: String): Claim {
        if (remainingMillis() <= 0L) return Claim.TIME_LIMIT_REACHED
        if (key.isBlank()) return Claim.LIMIT_REACHED
        if (key in calls.keys) return Claim.DUPLICATE
        // A successful, distinct result can fund two more requests. Bound each tool
        // separately so an unavailable search service cannot disable page reads.
        val limit = if (adaptive) minOf(calls.limit * 4, calls.limit + 2 * calls.successes) else calls.limit
        if (calls.count >= limit || (adaptive && calls.failures >= 3)) return Claim.LIMIT_REACHED
        calls.keys += key
        calls.count++
        return Claim.ALLOWED
    }

    suspend fun search(query: String, run: suspend () -> Pair<Boolean, String>): Pair<Boolean, String> =
        lookup(searches, normalizeSearchQuery(query), run)

    suspend fun fetch(rawUrl: String, run: suspend () -> Pair<Boolean, String>): Pair<Boolean, String> =
        lookup(fetches, normalizeUrl(rawUrl), run)

    private suspend fun lookup(
        calls: Calls,
        key: String,
        run: suspend () -> Pair<Boolean, String>,
    ): Pair<Boolean, String> {
        currentCoroutineContext().ensureActive()
        if (key.isBlank()) return false to "请提供有效的${calls.label}参数。"
        synchronized(this) {
            when (claim(calls, key)) {
                Claim.ALLOWED -> {
                    if (active == 0 && adaptive) startedNanos = nanoTime()
                    active++
                    calls.running++
                }
                Claim.DUPLICATE -> return false to "本轮已请求过相同的${calls.label}内容，请勿重复请求。$NEXT"
                Claim.LIMIT_REACHED -> {
                    val reason = when {
                        adaptive && calls.failures >= 3 -> "连续未取得可用结果"
                        calls.running > 0 -> "已有请求在处理，请先检查其结果"
                        else -> "次数已用完"
                    }
                    return false to "本轮${calls.label}$reason。$NEXT"
                }
                Claim.TIME_LIMIT_REACHED -> return false to "本轮联网时间已用完。$NEXT"
            }
        }
        var useful = false
        try {
            val result = withTimeoutOrNull(remainingMillis()) { run() }
                ?: return false to "本轮联网超时，请勿重复请求。$NEXT"
            currentCoroutineContext().ensureActive()
            useful = result.first && result.second.isNotBlank()
            return result
        } finally {
            synchronized(this) {
                // Keep the reservation even on an ambiguous failure or cancellation.
                calls.running--
                active--
                if (active == 0 && adaptive) spentNanos += nanoTime() - startedNanos
                if (useful) {
                    calls.successes++
                    calls.failures = 0
                } else {
                    calls.failures++
                }
            }
        }
    }

    @Synchronized
    fun remainingMillis(): Long {
        // Parallel calls share one interval. Model thinking, local tools and time
        // spent waiting for user input between intervals are free for task callers.
        val runningNanos = if (adaptive && active == 0) 0L else nanoTime() - startedNanos
        return (maxDurationMs - (spentNanos + runningNanos) / 1_000_000L).coerceAtLeast(0L)
    }

    private fun normalizeSearchQuery(query: String): String =
        query.lowercase(Locale.ROOT).replace(SEPARATORS, "")

    private fun normalizeUrl(rawUrl: String): String =
        runCatching {
            val uri = URI(rawUrl.trim())
            val scheme = uri.scheme?.lowercase(Locale.ROOT).orEmpty()
            val host = uri.host?.lowercase(Locale.ROOT).orEmpty()
            if ((scheme != "http" && scheme != "https") || host.isBlank()) return@runCatching ""
            val normalizedHost = host.removePrefix("www.")
            val port = uri.port.takeIf { it > 0 && it != 80 && it != 443 }?.let { ":$it" }.orEmpty()
            val path = uri.normalize().rawPath.orEmpty().trimEnd('/').ifBlank { "/" }
            val query = uri.rawQuery.orEmpty().split('&')
                .filter { part ->
                    part.isNotBlank() && part.substringBefore('=').lowercase(Locale.ROOT).let { name ->
                        !name.startsWith("utm_") && name !in TRACKING_PARAMS
                    }
                }
                .sorted()
                .joinToString("&")
            "$normalizedHost$port$path${query.takeIf { it.isNotBlank() }?.let { "?$it" }.orEmpty()}"
        }.getOrDefault("")
}
