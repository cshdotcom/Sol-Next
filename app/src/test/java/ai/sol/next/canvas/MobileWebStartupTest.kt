// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import org.junit.Assert.*
import org.junit.Test

class MobileWebStartupTest {
    @Test fun providerStartupIsQueuedOnceAndDoesNotGateTheOnlyRenderer() {
        val pending = ArrayDeque<Runnable>()
        val startup = MobileWebStartup { pending.addLast(it) }
        val events = mutableListOf<String>()
        repeat(3) {
            startup.request { background ->
                events.add("start")
                background.execute { events.add("ready") }
            }
        }
        assertTrue(events.isEmpty())
        assertEquals(1, pending.size)
        pending.removeFirst().run()
        val renderer = MobileRenderer<Any>({}, { _, _ -> }, { fail() })
        renderer.mount({ Any() }) { events.add("page") }
        pending.removeFirst().run()
        startup.request { fail("activity recreation restarted the provider") }
        assertTrue(pending.isEmpty())
        assertEquals(listOf("start", "page", "ready"), events)
        renderer.release()
    }

    @Test fun synchronousAndDeferredProviderErrorsRemainOptional() {
        val pending = ArrayDeque<Runnable>()
        val background = Executor { pending.addLast(it) }
        MobileWebStartup(background).request { throw NoClassDefFoundError("provider") }
        MobileWebStartup(background).request { it.execute { error("provider") } }
        MobileWebStartup { throw RejectedExecutionException() }.request { fail() }
        repeat(3) { pending.removeFirst().run() }
        assertTrue(pending.isEmpty())
    }

    @Test fun chatIsAVisibleBackdropUnlessAnOpaquePanelIsMounted() {
        assertFalse(mobileWebCovered(nativePanel = false, nativeDialog = false, permissions = false))
        assertFalse(mobileWebCovered(nativePanel = false, nativeDialog = true, permissions = false))
        assertFalse(mobileWebCovered(nativePanel = false, nativeDialog = true, permissions = true))
        assertTrue(mobileWebCovered(nativePanel = false, nativeDialog = false, permissions = true))
        assertTrue(mobileWebCovered(nativePanel = true, nativeDialog = false, permissions = false))
        assertTrue(mobileWebCovered(nativePanel = true, nativeDialog = true, permissions = true))
    }
}
