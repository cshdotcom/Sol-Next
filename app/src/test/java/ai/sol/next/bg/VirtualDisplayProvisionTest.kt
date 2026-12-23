// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import org.junit.Assert.*
import org.junit.Test

class VirtualDisplayProvisionTest {
    @Test fun completedDisplayBelongsToCaller() {
        val request = VirtualDisplayProvision<String> { fail() }
        request.produce { "screen" }
        assertEquals("screen", request.take(0L))
    }

    @Test fun expiredQueueDoesNotAllocate() {
        val request = VirtualDisplayProvision<String> { fail() }
        assertNull(request.take(0L))
        request.produce { throw AssertionError("must not allocate") }
    }

    @Test fun lateCompletionDisposesEvenWithoutPool() {
        val released = mutableListOf<String>()
        val request = VirtualDisplayProvision<String> { released.add(it) }
        request.produce {
            assertNull(request.take(0L))
            "late"
        }
        assertEquals(listOf("late"), released)
    }
}
