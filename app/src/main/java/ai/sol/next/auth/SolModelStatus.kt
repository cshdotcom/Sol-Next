// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.auth

import java.io.IOException
import java.io.InterruptedIOException
import java.util.IdentityHashMap
import javax.net.ssl.SSLException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import okhttp3.Request

/** Sanitized reasons only. Never attach a response, URL, session or underlying socket exception. */
internal enum class StatusProblem {
    NETWORK, TIMEOUT, SECURE_CONNECTION, RATE_LIMIT, SERVER, RESPONSE,
}

internal class ModelStatusFailure(
    val problem: StatusProblem,
    val retryable: Boolean = false,
) : IOException()

internal object SolModelStatus {
    fun accepts(request: Request): Boolean = request.method == "GET" &&
        request.body == null && request.url == SolModelServiceProtocol.statusUrl

    fun parse(reply: JsonObject): ModelServiceStatus = try {
        SolModelServiceProtocol.status(reply) ?: throw ModelServiceDenied()
    } catch (_: ModelServiceUnavailable) {
        throw ModelStatusFailure(StatusProblem.RESPONSE)
    }

    fun transport(error: IOException): ModelStatusFailure = when (error) {
        is SSLException -> ModelStatusFailure(StatusProblem.SECURE_CONNECTION)
        is InterruptedIOException -> ModelStatusFailure(StatusProblem.TIMEOUT, true)
        else -> ModelStatusFailure(StatusProblem.NETWORK, true)
    }

    fun http(code: Int, retryAfter: Boolean): IOException = when (code) {
        401, 403 -> ModelServiceDenied(needsLogin = true)
        408 -> ModelStatusFailure(StatusProblem.TIMEOUT, !retryAfter)
        429 -> ModelStatusFailure(StatusProblem.RATE_LIMIT)
        in 500..599 -> ModelStatusFailure(StatusProblem.SERVER, !retryAfter && code in setOf(500, 502, 503, 504))
        else -> ModelStatusFailure(StatusProblem.RESPONSE)
    }

    // The model announcement, settings and activation can be live at once. Serialize them
    // per login, without caching balances, errors or credentials beyond the in-flight calls.
    private class Lane {
        val lock = Mutex()
        var users = 0
    }
    private val lanes = IdentityHashMap<Any, Lane>()

    suspend fun <T> serialized(owner: Any, block: suspend () -> T): T {
        val lane = synchronized(lanes) { lanes.getOrPut(owner) { Lane() }.also { it.users++ } }
        return try {
            lane.lock.withLock { block() }
        } finally {
            synchronized(lanes) { if (--lane.users == 0) lanes.remove(owner) }
        }
    }

    // The sole production call site supplies the fixed, bodyless GET /status.
    suspend fun read(
        owner: Any,
        current: () -> Boolean,
        load: suspend () -> ModelServiceStatus,
    ): ModelServiceStatus = withTimeoutOrNull(18_000L) {
        // Include waiting behind an activation or another status read in the same deadline.
        serialized(owner) { attemptRead(current, load) }
    } ?: throw ModelStatusFailure(StatusProblem.TIMEOUT)

    private suspend fun attemptRead(
        current: () -> Boolean,
        load: suspend () -> ModelServiceStatus,
    ): ModelServiceStatus {
        val started = System.nanoTime()
        for (attempt in 0..1) {
            currentCoroutineContext().ensureActive()
            if (!current()) throw ModelServiceDenied()
            try {
                val result = load()
                if (!current()) throw ModelServiceDenied()
                return result
            } catch (failure: ModelStatusFailure) {
                if (!current()) throw ModelServiceDenied()
                // A slow backend read already had a full chance. Retry only short-lived errors.
                if (attempt != 0 || !failure.retryable || System.nanoTime() - started > 6_000_000_000L)
                    throw failure
                delay(400)
            }
        }
        error("unreachable")
    }
}

/** A handoff may announce INTERNET before a route works. Preserve the single
 * reconnect for validation and ignore late changes from the retired network. */
internal class ModelNetworkRecovery(initial: Any?, initiallyReady: Boolean) {
    private var active = initial
    private var ready = initiallyReady

    fun available(next: Any) {
        if (active != next) {
            active = next
            ready = false
        }
    }

    fun lost(previous: Any) {
        if (active == previous) {
            active = null
            ready = false
        }
    }

    fun changed(network: Any, usable: Boolean): Boolean {
        if (network != active) return false
        val restored = !ready && usable
        ready = usable
        return restored
    }
}

/** Each failure episode gets at most one reconnect and one foreground recovery. */
internal class ModelStatusRecovery {
    private var pending = true
    private var foreground = false
    private var reconnect = false
    private var recovering = false

    fun reset() {
        foreground = false
        reconnect = false
        pending = false
        recovering = false
    }
    fun afterPortal() { pending = true }
    fun onFailure(problem: StatusProblem) {
        if (problem == StatusProblem.RATE_LIMIT || problem == StatusProblem.SECURE_CONNECTION ||
            problem == StatusProblem.RESPONSE) {
            reset()
            return
        }
        if (problem == StatusProblem.SERVER) reconnect = false
        if (recovering) return
        recovering = true
        foreground = problem == StatusProblem.NETWORK || problem == StatusProblem.TIMEOUT || problem == StatusProblem.SERVER
        reconnect = problem == StatusProblem.NETWORK || problem == StatusProblem.TIMEOUT
    }

    fun onResume(): Boolean {
        if (!pending && !foreground) return false
        pending = false
        foreground = false
        return true
    }

    fun onReconnect(): Boolean {
        if (!reconnect) return false
        reconnect = false
        return true
    }
}
