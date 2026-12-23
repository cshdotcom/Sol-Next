// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

@Suppress("UNUSED_PARAMETER")
class DisplayTaskReaderTest {
    class Task(@JvmField val displayId: Int)

    open class Legacy {
        var tasks = emptyList<Task>()
        val limits = mutableListOf<Int>()
        fun getTasks(limit: Int, keepExtras: Boolean, visible: Boolean): List<Task> {
            limits += limit
            return tasks.take(limit)
        }
    }

    class Scoped : Legacy() {
        var ignoresDisplay = false
        var unavailable = false
        fun getTasks(limit: Int, keepExtras: Boolean, visible: Boolean, display: Int): List<Task> {
            limits += limit
            if (unavailable) error("unavailable")
            val selected = if (ignoresDisplay) tasks else tasks.filter { it.displayId == display }
            return selected.take(limit)
        }
    }

    @Test fun freshForegroundQueriesOnlyAskForOneItemAndNeverReuseResults() {
        val manager = Scoped()
        val reader = DisplayTaskReader(manager, Task::class.java)
        val first = Task(7)
        val next = Task(7)
        manager.tasks = listOf(Task(0), first, next)
        assertSame(first, reader.top(7))
        manager.tasks = listOf(Task(0), next, first)
        assertSame(next, reader.top(7))
        manager.tasks = listOf(Task(0))
        assertNull(reader.top(7))
        assertEquals(listOf(1, 1, 1), manager.limits)
    }

    @Test fun fullStackForAudioAndMigrationRemainsAvailable() {
        val manager = Scoped()
        val reader = DisplayTaskReader(manager, Task::class.java)
        manager.tasks = List(32) { Task(7) } + listOf(Task(0))
        assertEquals(manager.tasks.take(32), reader.all(7))
        assertEquals(listOf(32), manager.limits)
    }

    @Test fun legacyAndFailedScopedOverloadKeepCompleteSearchBeforeFiltering() {
        for (manager in listOf(Legacy(), Scoped().apply { unavailable = true })) {
            val reader = DisplayTaskReader(manager, Task::class.java)
            val target = Task(7)
            manager.tasks = List(48) { Task(0) } + target
            assertSame(target, reader.top(7))
            assertEquals(50, manager.limits.last())
            assertEquals(listOf(target), reader.all(7))
            assertNull(reader.top(4))
        }
    }

    @Test fun faultyVendorFilterCannotReturnAnUnrelatedDisplay() {
        val manager = Scoped().apply { ignoresDisplay = true }
        val reader = DisplayTaskReader(manager, Task::class.java)
        val target = Task(7)
        manager.tasks = listOf(Task(0), target)
        assertSame(target, reader.top(7))
        assertEquals(listOf(1, 32), manager.limits)
        assertNull(reader.top(9))
    }
}
