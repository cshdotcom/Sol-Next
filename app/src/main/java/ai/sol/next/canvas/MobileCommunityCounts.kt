// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import android.os.SystemClock
import java.util.concurrent.TimeUnit
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request

/** Public release asset downloads, including repeats. Never derived from user accounts. */
@Serializable
internal data class MobileCommunityCounts(val downloads: Long, val updatedAt: Long) {
    fun usableAt(now: Long) = downloads in 0..9_007_199_254_740_991L && updatedAt > 0 &&
        updatedAt in (now - 15 * 60_000L)..(now + 5 * 60_000L)

    companion object {
        fun parse(body: String, now: Long): MobileCommunityCounts? = runCatching {
            require(body.length <= 512)
            Json.decodeFromString<MobileCommunityCounts>(body).takeIf { it.usableAt(now) }
        }.getOrNull()
    }
}

internal object MobileCommunityFeed {
    private val http by lazy {
        OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false).callTimeout(5, TimeUnit.SECONDS).build()
    }
    private var cached: MobileCommunityCounts? = null
    private var nextRefresh = 0L

    /** Only called on IO. No authentication headers, cookies or installation identifiers. */
    @Synchronized
    fun read(): MobileCommunityCounts? {
        val elapsed = SystemClock.elapsedRealtime()
        if (elapsed >= nextRefresh) {
            nextRefresh = elapsed + 45_000
            val fresh = runCatching {
                val request = Request.Builder().url("https://dl.solnext.app/fast/community-counts.json")
                    .header("Cache-Control", "no-cache").build()
                http.newCall(request).execute().use {
                    if (it.code != 200) return@use null
                    MobileCommunityCounts.parse(it.peekBody(513).string(), System.currentTimeMillis())
                }
            }.getOrNull()
            if (fresh != null && fresh.updatedAt >= (cached?.updatedAt ?: 0L)) cached = fresh
        }
        return cached?.takeIf { it.usableAt(System.currentTimeMillis()) }
    }
}
