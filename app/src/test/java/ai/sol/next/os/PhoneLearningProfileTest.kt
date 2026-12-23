package ai.sol.next.os

import ai.sol.next.core.agent.UiBounds
import ai.sol.next.core.agent.UiElement
import ai.sol.next.core.agent.UiSnapshot
import ai.sol.next.personal.SolLocalCipher
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class PhoneLearningProfileTest {
    private fun withProfiles(block: suspend CoroutineScope.(File) -> Unit) = runBlocking {
        val dir = Files.createTempDirectory("phone-learning").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            withTimeout(12000) { block(scope, dir) }
        } finally {
            scope.coroutineContext.job.cancelAndJoin()
            dir.deleteRecursively()
        }
        Unit
    }

    @Test fun encryptedProfilesIsolateUsersAndDrainPendingWorkBeforeReload() = withProfiles { dir ->
        val first = PhoneLearningProfile(dir, "a", this)
        first.ready.await()
        first.model.recordTransition("privatePage", "press:privateTarget", "privateResult", true)
        first.retire()
        val other = PhoneLearningProfile(dir, "b", this, first.writer)
        other.ready.await()
        assertEquals(0L, other.model.snapshot.value.totalTransitions)
        other.model.recordTransition("otherPage", "back", "next", false)
        other.retire()
        val reloaded = PhoneLearningProfile(dir, "a", this, other.writer)
        reloaded.ready.await()
        assertTrue(reloaded.enabled)
        assertNull(reloaded.error.value)
        assertEquals(1, reloaded.model.predictAction("privatePage", "press:privateTarget").priorTrials)
        assertEquals(0, reloaded.model.predictAction("otherPage", "back").priorTrials)
        val bytes = dir.resolve("local-graph-a.bin").readBytes()
        assertFalse(bytes.decodeToString().contains("actionSig"))
        val data = SolLocalCipher("sol_local_actions_v1").decrypt(bytes).decodeToString()
        assertTrue(data.contains("actionSig"))
        assertFalse(data.contains("private"))
    }

    @Test fun clearingWhilePausedCannotBeUndoneByDelayedFeedbackOrRestart() = withProfiles { dir ->
        val first = PhoneLearningProfile(dir, "a", this)
        first.ready.await()
        val target = UiElement(1, "tab", "Schedule", bounds = UiBounds(20, 670, 400, 820),
            clickable = true, resourceId = "app/calendar")
        val frame = UiSnapshot(1, pkg = "test.calendar", elements = listOf(target))
        val oldRanker = first.ranker
        val choice = oldRanker.choose(frame, target.label)!!
        oldRanker.feedback(choice, true)
        val oldEntry = first.entries.context(frame.pkg, "v1")!!
        oldEntry.verified(oldEntry.ticket(frame, "press", target))
        assertEquals(1, first.entries.export().entries.size)
        first.model.recordTransition("home", "press", "detail", true)
        val pending = first.model.begin("home", "press")!!
        assertTrue(first.configure(enable = false, clear = false))
        assertFalse(first.enabled)
        assertEquals(1L, first.model.snapshot.value.totalTransitions)
        assertTrue(first.configure(enable = null, clear = true))
        oldRanker.feedback(choice, true)
        oldEntry.verified(oldEntry.ticket(frame, "press", target))
        first.model.observe(pending, "detail", true)
        first.retire()
        val next = PhoneLearningProfile(dir, "a", this, first.writer)
        next.ready.await()
        assertFalse(next.enabled)
        assertTrue(next.configure(enable = true, clear = false))
        assertTrue(next.enabled)
        assertEquals(0L, next.model.snapshot.value.totalTransitions)
        assertEquals(0L, next.ranker.export().observations)
        assertTrue(next.entries.export().entries.isEmpty())
    }

    @Test fun unreadableVaultIsNeverReplacedWithoutExplicitClear() = withProfiles { dir ->
        val graph = dir.resolve("local-graph-a.bin")
        val original = "unreadable".encodeToByteArray()
        graph.writeBytes(original)
        val first = PhoneLearningProfile(dir, "a", this)
        first.ready.await()
        assertFalse(first.enabled)
        assertNotNull(first.error.value)
        assertFalse(first.configure(enable = true, clear = false))
        first.retire()
        first.writer.join()
        assertArrayEquals(original, graph.readBytes())
        val next = PhoneLearningProfile(dir, "a", this)
        next.ready.await()
        assertTrue(next.configure(enable = null, clear = true))
        assertFalse(next.enabled)
        assertNull(next.error.value)
        assertFalse(original.contentEquals(graph.readBytes()))
    }
}
