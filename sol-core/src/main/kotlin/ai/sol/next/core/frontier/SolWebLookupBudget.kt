/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.core.frontier

import java.net.URI
import java.util.Locale

/** Thread-safe per-turn guard against repeated web calls that can stall a live lookup. */
class SolWebLookupBudget(
    initialSearchAlreadyDone: Boolean = false,
    initialSearchQuery: String = "",
    private val maxSearchCalls: Int = 3,
    private val maxFetchCalls: Int = 4,
    private val maxDurationMs: Long = 120_000L,
) {
    enum class Claim { ALLOWED, DUPLICATE, LIMIT_REACHED, TIME_LIMIT_REACHED }

    private val startedNanos = System.nanoTime()
    private val searches = HashSet<String>()
    private val fetches = HashSet<String>()
    private var searchCount = if (initialSearchAlreadyDone) 1 else 0

    private companion object {
        val TRACKING_PARAMS = setOf("fbclid", "gclid", "dclid", "msclkid", "yclid", "mc_cid", "mc_eid")
    }

    init {
        normalizeSearchQuery(initialSearchQuery).takeIf { initialSearchAlreadyDone && it.isNotBlank() }
            ?.let(searches::add)
    }

    @Synchronized
    fun claimSearch(query: String): Claim {
        if (remainingMillis() <= 0L) return Claim.TIME_LIMIT_REACHED
        val key = normalizeSearchQuery(query)
        if (key.isBlank()) return Claim.LIMIT_REACHED
        if (key in searches) return Claim.DUPLICATE
        if (searchCount >= maxSearchCalls) return Claim.LIMIT_REACHED
        searches += key
        searchCount++
        return Claim.ALLOWED
    }

    private fun normalizeSearchQuery(query: String): String =
        query.lowercase(Locale.ROOT).replace(Regex("[^\\p{L}\\p{N}]+"), "")

    @Synchronized
    fun claimFetch(rawUrl: String): Claim {
        if (remainingMillis() <= 0L) return Claim.TIME_LIMIT_REACHED
        val key = runCatching {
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
        if (key.isBlank()) return Claim.LIMIT_REACHED
        if (key in fetches) return Claim.DUPLICATE
        if (fetches.size >= maxFetchCalls) return Claim.LIMIT_REACHED
        fetches += key
        return Claim.ALLOWED
    }

    fun remainingMillis(): Long =
        (maxDurationMs - (System.nanoTime() - startedNanos) / 1_000_000L).coerceAtLeast(0L)
}
