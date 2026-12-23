// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.personal.LoginRecoveryFile
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Persist the one generated answer that has not yet been acknowledged by its original board.
 * This record is never a model request. Opening it cannot create, finish or alter a server task. */
internal class DotReplyRecovery(
    root: File, private val login: String, private val current: () -> Boolean,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val file = LoginRecoveryFile(root, "dot-v1")
    private val key = LoginRecoveryFile.digest(login)
    @Serializable
    private class Saved(
        val id: String, val prompt: String, val answer: String, val taskCreated: Long, val savedAt: Long,
    ) {
        fun same(reply: DotPendingSave) = reply.id == id && reply.prompt == prompt &&
            reply.answer == answer && reply.taskCreated == taskCreated
    }

    fun receipt(item: DotItem, answer: String): DotPendingSave {
        checkCurrent()
        require(item.state == "pending" && item.answer.isEmpty() && item.text.isNotBlank() && answer.isNotBlank())
        return DotPendingSave(item.id, item.text, answer, item.createdMs, key)
    }

    fun checkCurrent(reply: DotPendingSave? = null) {
        if (!current() || (reply != null && reply.loginKey != key)) throw DotProblem("account")
    }

    private suspend fun <T> change(reply: DotPendingSave?, block: LoginRecoveryFile.Record.(Saved?) -> T): T {
        checkCurrent(reply)
        val result = try {
            file.edit(login) {
                checkCurrent(reply)
                val saved = text?.let { Json.decodeFromString<Saved>(it) }
                val valid = saved?.takeIf { now() - it.savedAt <= LoginRecoveryFile.RETENTION }
                if (valid == null) text = null
                block(valid).also { checkCurrent(reply) }
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: DotProblem) {
            throw error
        } catch (_: Exception) {
            throw DotProblem("recovery")
        }
        checkCurrent(reply)
        return result
    }

    suspend fun restore(): DotPendingSave? = change(null) { saved ->
        saved?.let { DotPendingSave(it.id, it.prompt, it.answer, it.taskCreated, key, retained = true) }
    }

    suspend fun retain(reply: DotPendingSave) {
        change(reply) { saved ->
            if (saved != null && !saved.same(reply)) throw DotProblem("conflict")
            if (saved == null) {
                // An old window must not recreate an answer already discarded or acknowledged.
                if (reply.retained) throw DotProblem("missing")
                text = Json.encodeToString(Saved(reply.id, reply.prompt, reply.answer,
                    checkNotNull(reply.taskCreated), now()))
            }
        }
        reply.retained = true
    }

    suspend fun remove(reply: DotPendingSave) = change(reply) { saved ->
        // Late acknowledgement of an old answer never removes a newer one.
        if (saved != null && !saved.same(reply)) throw DotProblem("conflict")
        text = null
    }
}
