// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.personal.LoginRecoveryFile
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DotReplyRecoveryTest {
    @get:Rule val dir = TemporaryFolder()
    private val login = "dot-user@1001"
    private val item = DotItem("private-id", "原始问题", "", "pending", 123L)
    private val body = "未保存的回答\n第二段"
    private val done = item.copy(state = "answered", answer = body)
    private fun board(row: DotItem) = DotBoard("Dot", "", listOf(row))
    private fun store(account: String = login) = DotReplyRecovery(dir.root, account, { true })

    @Test fun coldStartRetainsOnlyEncryptedOriginalAndLostAcknowledgementNeverWritesAgain() = runTest {
        val source = store()
        val reply = source.receipt(item, body)
        source.retain(reply)
        val disk = dir.root.walkTopDown().single { it.extension == "enc" }
        for (secret in listOf(login, item.id, item.text, body)) {
            assertFalse(secret in disk.name)
            assertFalse(secret in disk.readBytes().decodeToString())
        }
        val owner = Any()
        val account = MutableStateFlow<Any?>(owner)
        val work = DotReplyWork(backgroundScope, account)
        val reopened = checkNotNull(work.recover(owner, store()))
        assertEquals(item.id, reopened.id)
        assertEquals(body, reopened.answer)
        var writes = 0
        val verified = reopened.save(board(done)) { _, _ -> writes++; error("duplicate save") }
        assertEquals(board(done), verified)
        assertEquals(0, writes)
        store().remove(reopened)
        assertNull(work.recover(owner, store()))
        assertFalse(disk.exists())
        assertEquals("missing", (runCatching { source.retain(reply) }.exceptionOrNull() as DotProblem).code)
    }

    @Test fun exactOriginalMaySaveOnceButCreationTimeConflictsAndCrossLoginCannotReadOrClear() = runTest {
        val source = store()
        source.retain(source.receipt(item, body))
        val loaded = checkNotNull(store().restore())
        val writes = mutableListOf<String>()
        suspend fun finish(id: String, answer: String): DotBoard {
            assertEquals(item.id, id)
            writes += answer
            return board(done)
        }
        assertTrue(runCatching { loaded.save(board(item.copy(createdMs = 124)), ::finish) }.isFailure)
        assertEquals(board(done), loaded.save(board(item), ::finish))
        assertEquals(listOf(body), writes)
        for (other in listOf("dot-user@1002", "other@1001")) {
            val separate = store(other)
            assertNull(separate.restore())
            assertTrue(runCatching { separate.remove(loaded) }.isFailure)
            assertTrue(runCatching { separate.retain(loaded) }.isFailure)
        }
        val newReply = source.receipt(item.copy(id = "new"), "other answer")
        assertTrue(runCatching { source.retain(newReply) }.isFailure)
        assertEquals(body, store().restore()?.answer)
        source.remove(loaded)
        source.retain(newReply)
        assertTrue(runCatching { source.remove(loaded) }.isFailure)
        assertEquals("new", store().restore()?.id)
    }

    @Test fun expiredMissingOrCorruptLoginDataCannotBeReused() = runTest {
        var now = 1L
        var valid = true
        val source = DotReplyRecovery(dir.root, login, { valid }, { now })
        val original = source.receipt(item, body)
        source.retain(original)
        valid = false
        assertTrue(runCatching { source.restore() }.isFailure)
        valid = true
        now += LoginRecoveryFile.RETENTION + 1
        assertNull(source.restore())
        source.retain(source.receipt(item, body))
        val disk = dir.root.walkTopDown().single { it.extension == "enc" }
        val tampered = disk.readBytes().dropLast(1).toByteArray()
        disk.writeBytes(tampered)
        val problem = runCatching { source.restore() }.exceptionOrNull()
        assertEquals("recovery", (problem as DotProblem).code)
        assertArrayEquals(tampered, disk.readBytes())
    }
}
