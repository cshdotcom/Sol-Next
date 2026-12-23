// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Test

class MobileRendererTest {
    private val events = mutableListOf<String>()
    private val view = Any()
    private val renderer = MobileRenderer<Any>(
        disconnect = { events.add("disconnect") },
        destroy = { _, healthy -> events.add(if (healthy) "stop/destroy" else "destroy") },
        failed = { events.add(it.name) },
    )

    @Test fun providerMissingShowsFailureOnceAndDoesNotRetry() {
        renderer.mount({ throw IllegalStateException("provider details") }) { fail() }
        renderer.mount({ error("retry") }) { fail() }
        renderer.update { fail() }
        renderer.release()
        assertEquals(listOf("PROVIDER"), events)
    }

    @Test fun providerLinkageErrorDuringSetupReleasesPartialView() {
        renderer.mount({ view }) { throw NoClassDefFoundError("provider module") }
        assertFalse(renderer.owns(view))
        renderer.release()
        assertEquals(listOf("disconnect", "destroy", "PROVIDER"), events)
    }

    @Test fun rendererDeathDisconnectsBeforeDestroyAndRejectsLateCallbacks() {
        renderer.mount({ view }) {}
        renderer.gone(view)
        renderer.gone(view)
        assertFalse(renderer.use(view) { fail() })
        renderer.update { fail() }
        renderer.release()
        assertEquals(listOf("disconnect", "destroy", "PROCESS"), events)
    }

    @Test fun lateRendererDeathCannotCloseNewTab() {
        renderer.mount({ view }) {}
        renderer.gone(Any())
        assertTrue(renderer.use(view) { events.add("ready") })
        renderer.release()
        renderer.gone(view)
        renderer.release()
        assertEquals(listOf("ready", "disconnect", "stop/destroy"), events)
    }

    @Test fun portFailureIsTerminalForThisRenderer() {
        renderer.mount({ view }) {}
        assertFalse(renderer.use(view) { throw IllegalStateException("port closed") })
        renderer.gone(view)
        assertEquals(listOf("disconnect", "destroy", "OPERATION"), events)
    }

    @Test fun rendererExitDuringLoadWinsOverProviderException() {
        renderer.mount({ view }) {}
        assertFalse(renderer.use(view) {
            renderer.gone(view)
            throw IllegalStateException("already gone")
        })
        assertEquals(listOf("disconnect", "destroy", "PROCESS"), events)
    }

    @Test fun recoveryRequiresNewNavigationOrExplicitReload() {
        assertTrue(mayOpenRenderer(null, 5, "navigate"))
        assertFalse(mayOpenRenderer(5, 5, "navigate"))
        for (action in listOf("layout", "back", "forward", "stop", "close")) {
            assertFalse(mayOpenRenderer(5, 6, action))
        }
        assertTrue(mayOpenRenderer(5, 6, "navigate"))
        assertTrue(mayOpenRenderer(5, 6, "reload"))
    }

    @Test fun cancellationAndVmFailuresAreNotConvertedToProviderFailures() {
        assertThrows(CancellationException::class.java) { webCall { throw CancellationException() } }
        assertThrows(OutOfMemoryError::class.java) { webCall { throw OutOfMemoryError("test") } }
    }
}
