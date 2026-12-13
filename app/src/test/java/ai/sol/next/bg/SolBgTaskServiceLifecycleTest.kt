package ai.sol.next.bg

import org.junit.Assert.*
import org.junit.Test

class SolBgTaskServiceLifecycleTest {
    @Test fun queuedNewStartKeepsForeground() {
        var demoted = false
        assertFalse(stopIdleForeground(true, 0, 8, { delivered ->
            assertEquals(8, delivered)
            false // Android has already accepted start 9.
        }) { demoted = true })
        assertFalse(demoted)
    }

    @Test fun newTaskInvalidatesQueuedIdleStop() {
        assertFalse(stopIdleForeground(true, 1, 8, { error("Must not stop an active task") }) {
            error("Must retain notification")
        })
    }

    @Test fun replacedInstanceAndUndeliveredStartCannotStop() {
        for ((current, id) in listOf(false to 8, true to 0)) {
            assertFalse(stopIdleForeground(current, 0, id, { error("Stale stop") }) {
                error("Stale demotion")
            })
        }
    }

    @Test fun demotionOccursOnlyAfterLatestStopAccepted() {
        val events = mutableListOf<String>()
        assertTrue(stopIdleForeground(true, 0, 9, {
            events += "stop:$it"
            true
        }) { events += "demote" })
        assertEquals(listOf("stop:9", "demote"), events)
    }
}
