// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/** Only authenticated v2 command replies can satisfy a request. A sent frame isn't a result. */
internal data class DesktopCommandReceipt(
    val commandId: String,
    val ok: Boolean,
    val exitCode: Int?,
    val stdout: String,
    val stderr: String,
    val truncated: Boolean,
) {
    val succeeded: Boolean get() = ok && exitCode == 0

    fun summary(limit: Int, empty: String): String {
        val value = if (succeeded) {
            stdout.ifBlank { empty }
        } else {
            val error = stderr.ifBlank { stdout }
            "电脑未确认执行成功（退出码 ${exitCode ?: "未知"}）" + if (error.isBlank()) "" else "\n$error"
        }
        return value.take(limit) + if (truncated || value.length > limit) "\n[输出已截断]" else ""
    }
}

/** The same machine can answer multiple file/Git operations out of order. */
internal class DesktopCommandReceipts {
    private data class Request(val machineId: String, val commandId: String)
    private val waiting = ConcurrentHashMap<Request, CompletableDeferred<DesktopCommandReceipt?>>()

    suspend fun request(
        machineId: String,
        commandId: String,
        waitMs: Long,
        send: suspend () -> Boolean,
    ): DesktopCommandReceipt? {
        val key = Request(machineId, commandId)
        val result = CompletableDeferred<DesktopCommandReceipt?>()
        check(waiting.putIfAbsent(key, result) == null)
        try {
            // Register first. A local reply may arrive before the POST returns.
            if (!send() && !result.isCompleted) return null
            return withTimeoutOrNull(waitMs) { result.await() }
        } finally {
            waiting.remove(key, result)
        }
    }

    fun deliver(machineId: String, receipt: DesktopCommandReceipt): Boolean =
        waiting[Request(machineId, receipt.commandId)]?.complete(receipt) == true

    fun reset() {
        waiting.values.forEach { it.complete(null) }
    }
}
