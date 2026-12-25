/* SPDX-License-Identifier: Apache-2.0 */
package ai.sol.next.skydive

import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class CodexVoiceHandoffsTest {
    private val queue = CodexVoiceHandoffs
    private val owner = "account@1"

    @After fun clear() = queue.setPath(null, "")

    @Test fun acknowledgementRequiresMatchingOwnerAndFirstItemForPath() {
        assertFalse(queue.enqueue(null, "invalid"))
        assertTrue(queue.enqueue(owner, "one"))
        assertTrue(queue.enqueue(owner, "two"))
        assertNull(queue.pending.value.first().path)
        queue.setPath(owner, "/a")
        queue.setPath(owner, "/b")
        assertTrue(queue.enqueue(owner, "three"))
        val (a, b, c) = queue.pending.value
        assertEquals(listOf("/a", "/a", "/b"), queue.pending.value.map { it.path })
        assertFalse(queue.acknowledge("other@2", a.id, "/a"))
        assertFalse(queue.acknowledge(owner, a.id, "/b"))
        assertFalse(queue.acknowledge(owner, b.id, "/a"))
        assertTrue(queue.acknowledge(owner, c.id, "/b"))
        assertTrue(queue.acknowledge(owner, a.id, "/a"))
        assertFalse(queue.acknowledge(owner, a.id, "/a"))
        assertEquals(listOf(b), queue.pending.value)
    }

    @Test fun overflowDoesNotEvictAndReloginClearsPreviousDrafts() {
        queue.setPath(owner, "/a")
        repeat(queue.CAPACITY) { assertTrue(queue.enqueue(owner, it.toString())) }
        assertFalse(queue.enqueue(owner, "overflow"))
        assertEquals("0", queue.pending.value.first().text)
        queue.setPath("account@2", "/a")
        assertTrue(queue.pending.value.isEmpty())
        assertFalse(queue.enqueue(owner, "old"))
        assertTrue(queue.enqueue("account@2", "fresh"))
    }

    @Test fun stepLimitOnlyCountsVerifiedScreenActions() {
        val progress = SkydiveGoalProgress()
        progress.record("click", true)
        progress.record("wait", true)
        progress.record("type_text", false)
        val pause = progress.limitMessage(22)
        assertTrue(pause.contains("22 步上限"))
        assertTrue(pause.contains("已验证 1 次操作"))
        assertTrue(pause.contains("1 次操作结果待核对"))
        assertTrue(pause.contains("重新查看屏幕"))
        assertFalse(pause.contains("已完成"))
    }
}
