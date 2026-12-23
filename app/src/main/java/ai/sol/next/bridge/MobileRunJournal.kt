// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import ai.sol.next.personal.LoginRecoveryFile
import ai.sol.next.personal.LoginRecoveryFile.Companion.digest
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

/** A durable reservation is made before submission. No worker, display or frame can be restored
 * from a receipt. Only an explicit pre-dispatch refusal may release a reservation for retry. */
internal class MobileRunJournal(root: File, private val now: () -> Long = System::currentTimeMillis) {
    private val file = LoginRecoveryFile(root, "screen-v1")

    @Serializable
    internal data class Entry(
        val id: String, val goalHash: String, val targetHash: String, val time: Long,
        val state: String = "unconfirmed", val action: Int = 0, val retryable: Boolean = false,
    )
    @Serializable
    private class Book(
        val entries: MutableList<Entry> = mutableListOf(),
        val retired: MutableSet<String> = mutableSetOf(),
        val unresolved: MutableSet<String> = mutableSetOf(),
    )
    // An interrupted job can have a final *report* without a verified result.
    // Changing the request id must not repeat actions already sent to the phone.
    private val Entry.hasUnresolvedWork: Boolean
        get() = state == "unconfirmed" || (action > 0 && state != "completed" && !retryable)
    internal class Conflict : Exception()
    private fun hash(account: String, input: String) = digest("$account\u0000$input")

    private suspend fun <T> edit(account: String, write: Boolean, block: Book.(Long) -> T): T =
        file.edit(account) {
            val book = text?.let { Json.decodeFromString<Book>(it) } ?: Book()
            val at = now()
            // Discard expired receipt detail. Keep only anti-replay digests until logout.
            var excess = book.entries.count { it.state != "unconfirmed" } - 128
            val removed = book.entries.removeAll {
                val finished = it.state != "unconfirmed"
                if (at - it.time <= LoginRecoveryFile.RETENTION && (!finished || excess <= 0)) false else {
                    if (finished) excess--
                    if (!it.retryable) book.retired.add(hash(account, it.id))
                    if (it.hasUnresolvedWork) book.unresolved.add(it.goalHash)
                    true
                }
            }
            val result = book.block(at)
            if (write || removed) text = Json.encodeToString(book)
            result
        }

    /** null means this caller obtained the exclusive reservation. */
    suspend fun reserve(account: String, id: String, goal: String, target: String): Entry? =
        edit(account, true) { at ->
            val goalHash = hash(account, goal)
            val targetHash = hash(account, target)
            if (hash(account, id) in retired) throw Conflict()
            val existing = entries.firstOrNull { it.id == id }
            if (existing != null) {
                if (existing.goalHash != goalHash || (!existing.retryable && existing.targetHash != targetHash))
                    throw Conflict()
                if (!existing.retryable) return@edit existing
            }
            if (goalHash in unresolved) throw Conflict()
            // The client can lose the original ID entirely. A new ID does not resolve ambiguity.
            entries.firstOrNull { it.goalHash == goalHash && it.hasUnresolvedWork }?.let { return@edit it }
            if (existing != null) entries.remove(existing)
            entries.add(Entry(id, goalHash, targetHash, at))
            null
        }

    suspend fun receipts(account: String): List<Entry> = edit(account, false) { entries.toList() }

    suspend fun beforeAction(account: String, id: String, action: Int) = edit(account, true) { at ->
        val index = entries.indexOfFirst { it.id == id }
        val current = entries[index]
        check(current.state == "unconfirmed" && action > current.action)
        entries[index] = current.copy(time = at, action = action)
    }

    suspend fun finish(account: String, id: String, state: String, retryable: Boolean) = edit(account, true) { at ->
        val index = entries.indexOfFirst { it.id == id }
        val current = entries[index]
        check(current.state == "unconfirmed" && (!retryable || current.action == 0))
        entries[index] = current.copy(time = at, state = state, retryable = retryable)
    }
}
