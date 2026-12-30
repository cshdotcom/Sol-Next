// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import ai.sol.next.core.bridge.DesktopCliKind
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class DesktopCommandReceiptTest {
    private val replies = DesktopCommandReceipts()
    private fun ok(id: String) = DesktopCommandReceipt(id, true, 0, "out-$id", "", false)

    @Test fun monitorsBeforeSendingAndOnlyAcceptsOneMatchingReply() = runBlocking {
        val result = replies.request("mac", "a", 500) {
            assertFalse(replies.deliver("other", ok("a")))
            assertFalse(replies.deliver("mac", ok("b")))
            assertTrue(replies.deliver("mac", ok("a")))
            assertFalse(replies.deliver("mac", ok("a")))
            true
        }
        assertEquals(ok("a"), result)
        assertFalse(replies.deliver("mac", ok("a")))
    }

    @Test fun outOfOrderGitRepliesDoNotMix() = runBlocking {
        val diff = async(start = CoroutineStart.UNDISPATCHED) {
            replies.request("mac", "diff", 500) { true }
        }
        val status = async(start = CoroutineStart.UNDISPATCHED) {
            replies.request("mac", "status", 500) { true }
        }
        assertTrue(replies.deliver("mac", ok("status")))
        assertEquals("out-status", status.await()?.stdout)
        assertFalse(diff.isCompleted)
        assertTrue(replies.deliver("mac", ok("diff")))
        assertEquals("out-diff", diff.await()?.stdout)
    }

    @Test fun resettingConnectionUnblocksPendingRequestsWithoutResend() = runBlocking {
        var sends = 0
        val first = async(start = CoroutineStart.UNDISPATCHED) {
            replies.request("mac", "read", 500) { sends++; true }
        }
        replies.reset()
        assertNull(first.await())
        assertEquals(1, sends)
        assertFalse(replies.deliver("mac", ok("read")))
    }

    @Test fun interruptionDoesNotConsumeRepliesOfLaterOperations() = runBlocking {
        val interrupted = async(start = CoroutineStart.UNDISPATCHED) {
            replies.request("mac", "stopped", 500) { true }
        }
        interrupted.cancelAndJoin()
        assertFalse(replies.deliver("mac", ok("stopped")))
        assertNull(replies.request("mac", "late", 5) { true })
        assertFalse(replies.deliver("mac", ok("late")))
        assertNull(replies.request("mac", "failed", 500) { false })
        assertFalse(replies.deliver("mac", ok("failed")))
    }

    @Test fun aMatchingReceiptOutweighsAnAmbiguousPostResult() = runBlocking {
        assertEquals(ok("a"), replies.request("mac", "a", 500) {
            assertTrue(replies.deliver("mac", ok("a")))
            false
        })
    }

    @Test fun failuresAndOutputBoundsAreExplicit() {
        assertFalse(ok("a").copy(exitCode = null).succeeded)
        assertFalse(ok("a").copy(ok = false).succeeded)
        val failed = ok("a").copy(exitCode = 1, stderr = "denied")
        assertFalse(failed.succeeded)
        assertTrue(failed.summary(200, "").contains("denied"))
        assertEquals(" M path", ok("a").copy(stdout = " M path").summary(12, "empty"))
        assertEquals("empty", ok("a").copy(stdout = "").summary(12, "empty"))
        assertTrue(ok("a").summary(2, "empty").contains("截断"))
        assertTrue(ok("a").copy(truncated = true).summary(20, "empty").contains("截断"))
    }

    @Test fun switchAndRemovalDoNotCarryTerminalOrDirectoryToOtherComputer() {
        val first = PairedDesktopRecord("a", "A", "", "", "room1", "", "/first", "claude")
        val second = PairedDesktopRecord("b", "B", "", "", "room2", "", "/second", "codex")
        val switched = desktopMachineSelection(listOf(first, second), "b")
        assertEquals("/second", switched.cwd)
        assertEquals(DesktopCliKind.CODEX, switched.selectedCli)
        assertFalse(switched.online)
        assertFalse(switched.busy)
        assertTrue(switched.gitSummary.isEmpty())
        assertTrue(switched.lines.isEmpty())
        assertNull(switched.pendingApproval)
        assertNull(desktopMachineSelection(emptyList(), "").activeMachine)
    }

    @Test fun singleAttemptHandoffsUseOnlyTheCurrentMachinesLiveRelay() {
        val paired = PairedDesktopRecord("a", "A", "https://relay.invalid", "http://127.0.0.1", "a", "")
        val state = desktopMachineSelection(listOf(paired), "a").copy(online = true, transportLabel = DESKTOP_RELAY)
        assertTrue(state.hasActiveRelay("a"))
        assertFalse(state.hasActiveRelay("b"))
        assertFalse(state.copy(online = false).hasActiveRelay("a"))
        assertFalse(state.copy(transportLabel = "局域网直连").hasActiveRelay("a"))
        assertFalse(state.copy(pairedMachines = listOf(paired.copy(relayUrl = ""))).hasActiveRelay("a"))
    }
}
