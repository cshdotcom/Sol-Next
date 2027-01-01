// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.auth

import java.io.IOException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

internal enum class ManagedFailureStage(val streamCode: String? = null, val hint: String? = null) {
    QUEUE, ADMISSION, TICKET, NETWORK, INTERRUPTED, RESPONSE, CAPACITY, CONTEXT_CHANGED,
    FAILED("completion_failed", "内置模型服务未能完成本次回复。请核对已完成的操作，稍后从上次进度继续，未自动重发。"),
    TIMED_OUT("completion_timeout", "等待模型超时。请先核对进度，再从上次完成处继续。"),
    TRUNCATED("completion_truncated", "回复传输中断。请核对文件或屏幕进度，再继续任务。"),
    INVALID_TOOLS("invalid_tool_batch", "模型返回的工具名称、顺序或参数不完整，本批工具未交给 CLI 执行。请核对之前的进度后继续。"),
    MISSING_USAGE("missing_usage", "内置模型未返回完整用量信息，无法确认本轮结束。请核对任务进度，未自动重发。"),
    OUTPUT_LIMIT("output_limit", "已达到本次输出上限。请核对已写入的内容，再分段继续。"),
    FILTERED("content_filtered", "模型服务已停止输出。请调整请求后继续。")
}

// Carry a closed category through transport errors before the first SSE event.
// Neither provider text nor parser exception messages cross this boundary.
internal interface ManagedFailureSignal {
    val managedStage: ManagedFailureStage
}

// Preserve a local turn change through the transport's sanitized stream errors.
// It says nothing about authorization for other turns using the same selection.
internal class ManagedContextChanged : IOException(), ManagedFailureSignal {
    override val managedStage = ManagedFailureStage.CONTEXT_CHANGED
}

internal const val MANAGED_CAPACITY_UNAVAILABLE = "managed_capacity_unavailable"

// The service issues five-minute grants. HTTP Date is precise to one second.
// Count the entire trip against the lifetime, and use elapsed time including device sleep.
internal class ManagedTicketClock(
    serverDate: Long?, startedMs: Long, wallMs: Long, private val elapsed: () -> Long,
) : () -> Long {
    private val received = elapsed()
    private val origin = if (serverDate != null && serverDate in 1..Long.MAX_VALUE / 2)
        serverDate + 999L + (received - startedMs).coerceAtLeast(0L) else wallMs
    override fun invoke(): Long = origin + (elapsed() - received).coerceAtLeast(0L)
}

internal class UnsentManagedRequest(val expired: Boolean = false) : IOException()

internal fun canReconnectBeforeSend(e: IOException): Boolean =
    e is java.net.SocketException || e is java.net.UnknownHostException ||
        e is java.net.SocketTimeoutException || e is java.io.EOFException

/** One budget per unsent HTTP exchange, starting at the first confirmed miss.
 * A slow failed connect also uses this budget. Never wrap a live stream in a
 * reconnect timeout. Spread reconnects across a burst of waiting agents. */
internal class ManagedReconnectWindow(
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private val start = nowMs()
    private var retries = 0

    fun open(): Boolean = nowMs() - start in 0L until 5_000L

    fun nextDelay(): Long? {
        val base = when (retries++) {
            0 -> 140L
            1 -> 410L
            2 -> 980L
            3 -> 1_800L
            else -> return null
        }
        val wait = base + kotlin.random.Random.nextLong(base / 3)
        return wait.takeIf { nowMs() - start in 0L until (5_000L - wait) }
    }
}

// Only exchangeOnce can prove that a chat/ticket never reached the network
// interceptor. A raw socket exception, half-written POST, response or expired
// grant cannot authorize another attempt here, even during recovery.
internal suspend fun <T> beforeManagedSend(
    eligible: Boolean, current: () -> Boolean, attempt: suspend (Boolean) -> T,
): T {
    var recovery: ManagedReconnectWindow? = null
    while (true) {
        currentCoroutineContext().ensureActive()
        if (!current()) throw if (eligible) ManagedContextChanged() else ModelServiceDenied()
        try {
            return attempt(recovery != null)
        } catch (e: UnsentManagedRequest) {
            if (!eligible || e.expired) throw e
            currentCoroutineContext().ensureActive()
            if (!current()) throw ManagedContextChanged()
            val window = recovery ?: ManagedReconnectWindow().also { recovery = it }
            delay(window.nextDelay() ?: throw e)
            if (!window.open()) throw e
        }
    }
}

/** A fair per-login start budget matching model_service.rs model_run (12 burst, 2/s).
 * No background pump or orphaned permits. Cancelled waiters reserve no future slots.
 * The lock covers only admission, never ticket acquisition, HTTP or a stream callback.
 */
internal class ManagedAdmission(
    private val now: () -> Long = { System.nanoTime() / 1_000_000L },
    private val pause: suspend (Long) -> Unit = { delay(it) },
) {
    private val gate = Mutex()
    private var next = now()
    private var blockedUntil = next

    private suspend fun admit() {
        val admitted = withTimeoutOrNull(90_000L) {
            gate.withLock {
                // Virtual time admits 12 immediate requests, then one every 500 ms.
                val wait = maxOf(next - 11 * 500L, blockedUntil) - now()
                if (wait > 0L) pause(wait)
                currentCoroutineContext().ensureActive()
                next = maxOf(next, now()) + 500L
            }
            true
        }
        if (admitted != true) throw ModelServiceUnavailable(stage = ManagedFailureStage.QUEUE)
    }

    suspend fun <T> run(current: () -> Boolean, send: suspend () -> T): T {
        var retried = false
        while (true) {
            currentCoroutineContext().ensureActive()
            if (!current()) throw ManagedContextChanged()
            admit()
            if (!current()) throw ManagedContextChanged()
            try {
                return send()
            } catch (e: ModelServiceUnavailable) {
                // Both failures prove the model has not started. Never retry a generic
                // 429, ambiguous connection loss, a tool batch or a partial response.
                if (retried || (e.stage != ManagedFailureStage.ADMISSION &&
                        e.stage != ManagedFailureStage.QUEUE)) throw e
                retried = true
                if (e.stage == ManagedFailureStage.ADMISSION) gate.withLock {
                    blockedUntil = now() + 600L
                    next = maxOf(next, blockedUntil + 11 * 500L)
                }
            }
        }
    }
}

internal data class ManagedFailure(
    val code: Int, val label: String, val type: String, val message: String,
    val clearConsent: Boolean = false,
)

internal fun managedFailure(error: Exception, contextCurrent: Boolean = true): ManagedFailure {
    val failure = error as? ModelServiceUnavailable
    val status = failure?.httpStatus
    val stage = failure?.stage
    if (!contextCurrent || error is ManagedContextChanged || stage == ManagedFailureStage.CONTEXT_CHANGED) {
        return ManagedFailure(409, "Conflict", "turn_ended", "会话或模型已切换。请核对任务进度后再继续。")
    }
    if (stage?.streamCode != null && stage.hint != null) {
        val code = status ?: if (stage == ManagedFailureStage.TIMED_OUT) 504 else 502
        return ManagedFailure(code, "Model Request Failed", stage.streamCode, stage.hint)
    }
    return when {
        error is ModelServiceDenied && error.needsLogin ->
            ManagedFailure(401, "Unauthorized", "login_required", "登录已失效，请重新登录后继续。", clearConsent = true)
        error is ModelServiceDenied || error is ModelServiceOfferChanged ->
            ManagedFailure(403, "Forbidden", "model_authorization", "模型授权或服务条件已变化，请在模型服务中重新确认。",
                clearConsent = true)
        status == 402 ->
            ManagedFailure(402, "Payment Required", "insufficient_credit", "当前模型额度不足，请在模型服务中查看余额或选择其他模型。")
        status == 429 ->
            ManagedFailure(429, "Too Many Requests", "rate_limit", "已达到模型服务的请求频率或并发限制，请等待当前任务结束后继续。")
        status == 413 ->
            ManagedFailure(413, "Content Too Large", "payload_limit", "本次输入仍超过服务端限制，请缩小当前附件。会话记录已保留。")
        failure?.rejectedPayload == true ->
            ManagedFailure(400, "Bad Request", "invalid_request_error", "模型未接受本次输入，请核对当前附件和工具格式。")
        failure?.stage == ManagedFailureStage.QUEUE ->
            ManagedFailure(429, "Too Many Requests", "local_queue", "手机上的模型请求正在排队，本条尚未发出。请等待其他任务结束。")
        error is UnsentManagedRequest ->
            ManagedFailure(502, "Bad Gateway", "not_sent", "未能建立模型连接，本条尚未发出。请检查网络后继续。")
        failure?.stage == ManagedFailureStage.TICKET ->
            ManagedFailure(502, "Bad Gateway", "ticket_unavailable", "模型授权暂时未能完成，本条尚未发送。请检查网络和模型服务状态。")
        failure?.stage == ManagedFailureStage.CAPACITY ->
            ManagedFailure(503, "Service Unavailable", MANAGED_CAPACITY_UNAVAILABLE,
                "内置模型服务暂时不可用，无需个人充值。请核对任务进度，稍后继续或切换模型。")
        status == 502 || status == 503 ->
            ManagedFailure(status, "Model Request Failed", "upstream_error",
                "内置模型暂时无法回复。请先核对已完成的操作，再从上次进度继续或切换模型。")
        status != null && status in 400..599 ->
            ManagedFailure(status, "Model Request Failed", "upstream_error", "模型服务返回 HTTP $status。请核对任务进度后继续。")
        failure?.stage == ManagedFailureStage.INTERRUPTED || failure?.stage == ManagedFailureStage.NETWORK ->
            ManagedFailure(504, "Gateway Timeout", "connection_interrupted", "与模型的连接中断。请核对已完成的操作，再从上次进度继续。")
        else -> ManagedFailure(502, "Bad Gateway", "invalid_model_response", "未能读取有效的模型回复，请核对任务进度后继续。")
    }
}
