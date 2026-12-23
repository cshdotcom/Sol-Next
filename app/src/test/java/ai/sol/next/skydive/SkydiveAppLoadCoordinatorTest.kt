// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.skydive

import java.util.concurrent.Executor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SkydiveAppLoadCoordinatorTest {
    @Test
    fun scanRunsOnWorkerAndPublishesOnUiExecutor() {
        val worker = ArrayDeque<Runnable>()
        val ui = ArrayDeque<Runnable>()
        val coordinator = SkydiveAppLoadCoordinator<String>(
            worker = Executor { worker.addLast(it) },
            ui = Executor { ui.addLast(it) },
        )
        val events = mutableListOf<String>()

        coordinator.request(
            scan = { events += "scan"; "apps" },
            onLoaded = { events += "loaded:$it" },
        )

        assertTrue(events.isEmpty())
        worker.removeFirst().run()
        assertEquals(listOf("scan"), events)
        ui.removeFirst().run()
        assertEquals(listOf("scan", "loaded:apps"), events)
    }

    @Test
    fun staleScansAndResultsAfterCloseAreIgnored() {
        val worker = ArrayDeque<Runnable>()
        val ui = ArrayDeque<Runnable>()
        val coordinator = SkydiveAppLoadCoordinator<String>(
            worker = Executor { worker.addLast(it) },
            ui = Executor { ui.addLast(it) },
        )
        val loaded = mutableListOf<String>()
        coordinator.request({ "old" }, loaded::add)
        coordinator.request({ "new" }, loaded::add)

        worker.removeFirst().run()
        ui.removeFirst().run()
        assertTrue(loaded.isEmpty())
        worker.removeFirst().run()
        ui.removeFirst().run()
        assertEquals(listOf("new"), loaded)

        coordinator.request({ "late" }, loaded::add)
        worker.removeFirst().run()
        coordinator.close()
        ui.removeFirst().run()
        assertEquals(listOf("new"), loaded)
    }

    @Test
    fun failedScanLeavesExistingUiSnapshotUntouched() {
        val worker = ArrayDeque<Runnable>()
        val ui = ArrayDeque<Runnable>()
        val coordinator = SkydiveAppLoadCoordinator<String>(
            worker = Executor { worker.addLast(it) },
            ui = Executor { ui.addLast(it) },
        )
        val loaded = mutableListOf<String>()
        coordinator.request({ error("package manager unavailable") }, loaded::add)

        worker.removeFirst().run()
        assertTrue(ui.isEmpty())
        assertTrue(loaded.isEmpty())
    }
}
