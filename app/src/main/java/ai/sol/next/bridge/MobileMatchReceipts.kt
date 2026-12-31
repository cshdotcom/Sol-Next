// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import ai.sol.next.personal.LoginRecoveryFile
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** A private native record, independent of the transcript, model and WebView. */
internal class MobileMatchReceipts(root: () -> File, private val now: () -> Long = System::currentTimeMillis) {
    private val disk by lazy { LoginRecoveryFile(root(), "match-v1") }
    private val mutex = Mutex()
    private val ids = Regex("[a-zA-Z0-9_-]{1,160}")
    private val updates = MutableStateFlow(0L)
    val revision = updates.asStateFlow()
    data class Entry(val time: Long, val turn: String, val finished: Boolean, val detail: String)

    // A storage failure must not repeat a phone action or discard its current receipt.
    private val pending = linkedMapOf<String, Entry>()
    private fun key(owner: String, thread: String) =
        if (owner.isNotBlank() && '\u0000' !in owner && ids.matches(thread)) owner + '\u0000' + thread else null

    suspend fun record(owner: String, thread: String, turn: String, finished: Boolean, detail: String) {
        val key = key(owner, thread) ?: return
        if (!ids.matches(turn) || detail.isBlank() || detail.length > 8192) return
        mutex.withLock {
            val entry = Entry(now(), turn, finished, detail)
            if (pending[key]?.turn == turn) return
            try {
                disk.edit(key) {
                    if (text?.substringAfter('\n')?.substringBefore('\n') == turn) return@edit
                    text = listOf(entry.time, turn, finished, detail).joinToString("\n")
                }
                pending.remove(key)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                pending[key] = entry
                if (pending.size > 32) pending.remove(pending.keys.first())
            }
            updates.value++
        }
    }

    suspend fun latest(owner: String, thread: String): Entry? {
        val key = key(owner, thread) ?: return null
        return mutex.withLock {
            val entry = pending[key] ?: try {
                disk.edit(key) {
                    val fields = text?.split('\n', limit = 4) ?: return@edit null
                    if (fields.size != 4 || !ids.matches(fields[1])) return@edit null
                    Entry(fields[0].toLong(), fields[1], fields[2].toBooleanStrict(), fields[3])
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { null }
            entry?.takeIf { now() - it.time in 0L..LoginRecoveryFile.RETENTION }
        }
    }
}
