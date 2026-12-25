// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.auth

import java.io.IOException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal enum class ManagedFailureStage { QUEUE, TICKET, NETWORK, INTERRUPTED, RESPONSE }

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

// Only failures before the network interceptor can acquire a new connection.
// No replay after any HTTP response or a write with an unknown result.
internal suspend fun <T> beforeManagedSend(
    eligible: Boolean, current: () -> Boolean, attempt: suspend (Boolean) -> T,
): T {
    try {
        return attempt(false)
    } catch (e: UnsentManagedRequest) {
        if (!eligible || e.expired) throw e
        currentCoroutineContext().ensureActive()
        if (!current()) throw ModelServiceDenied()
        return attempt(true)
    }
}

internal data class ManagedFailure(val code: Int, val label: String, val type: String, val message: String)

internal fun managedFailure(error: Exception): ManagedFailure {
    val failure = error as? ModelServiceUnavailable
    val status = failure?.httpStatus
    return when {
        error is ModelServiceDenied && error.needsLogin ->
            ManagedFailure(401, "Unauthorized", "login_required", "登录已失效，请重新登录后继续。")
        error is ModelServiceDenied || error is ModelServiceOfferChanged ->
            ManagedFailure(403, "Forbidden", "model_authorization", "模型授权或服务条件已变化，请在模型服务中重新确认。")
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
        status != null && status in 400..599 ->
            ManagedFailure(status, "Model Request Failed", "upstream_error", "模型服务返回 HTTP $status。请核对任务进度后继续。")
        failure?.stage == ManagedFailureStage.INTERRUPTED || failure?.stage == ManagedFailureStage.NETWORK ->
            ManagedFailure(504, "Gateway Timeout", "connection_interrupted", "与模型的连接中断。请核对已完成的操作，再从上次进度继续。")
        else -> ManagedFailure(502, "Bad Gateway", "invalid_model_response", "未能读取有效的模型回复，请核对任务进度后继续。")
    }
}
