// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MobileCodexBrowserTest {
    private val owner = "alice@1"
    private val url = "https://example.org/"
    private val sent = mutableListOf<String>()
    private fun TestScope.bind(tabs: MobileBrowserRequests, account: String = owner) =
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
            tabs.serve(account) { id, target -> assertEquals(url, target); sent.add(id) }
        }

    @Test fun onlyTheOpeningThreadCanControlItsTabUntilManualReplacementOrReconnect() = runTest {
        val tabs = MobileBrowserRequests(StandardTestDispatcher(testScheduler))
        var count = 0
        val renderer = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
            tabs.serve(owner, { id, op, _, _, valid ->
                assertEquals("visible-tab", id)
                assertEquals("read", op)
                assertTrue(valid())
                count++
                true to "visible"
            }) { id, _ -> sent.add(id) }
        }
        suspend fun read(thread: String? = "thread1", current: Boolean = true) =
            tabs.act(owner, thread, "read", "", "") { current }.first
        assertFalse(read())
        val opening = async { tabs.open(owner, { true }, "thread1") { url } }
        runCurrent()
        assertFalse(read())
        tabs.receive(owner, sent.single(), true, url, "", "", "visible-tab")
        assertTrue(opening.await().first)
        assertFalse(read(null))
        assertFalse(read("thread2"))
        assertFalse(read(current = false))
        assertTrue(read())
        renderer.cancelAndJoin()
        bind(tabs)
        assertFalse(read())
        assertEquals(1, count)
    }

    @Test fun onlyTheMatchingReceiptCanVerifyLoading() = runTest {
        val tabs = MobileBrowserRequests(StandardTestDispatcher(testScheduler))
        assertFalse(tabs.open(owner, { true }) { url }.first)
        bind(tabs)
        assertFalse(tabs.open("alice@2", { true }) { url }.first)
        val result = async { tabs.open(owner, { true }) { url } }
        runCurrent()
        val id = sent.single()
        assertFalse(tabs.open(owner, { true }) { url }.first)
        tabs.receive("alice@2", id, true, url, "", "")
        tabs.receive(owner, "stale", true, url, "", "")
        runCurrent()
        assertFalse(result.isCompleted)
        tabs.receive(owner, id, true, url + "?secret=hidden", "Page", "")
        tabs.receive(owner, id, false, "", "", "late")
        assertTrue(result.await().first)
        assertTrue("Page" in result.await().second)
        assertFalse("secret" in result.await().second)
        assertEquals(1, sent.size)
    }

    @Test fun replacingOrClosingPortNeverReplaysNavigation() = runTest {
        val tabs = MobileBrowserRequests(StandardTestDispatcher(testScheduler))
        val first = bind(tabs)
        val old = async { tabs.open(owner, { true }) { url } }
        runCurrent()
        val oldId = sent.single()
        val second = bind(tabs)
        first.cancelAndJoin()
        assertFalse(old.await().first)
        assertEquals(1, sent.size)
        val next = async { tabs.open(owner, { true }) { url } }
        runCurrent()
        tabs.receive(owner, oldId, true, url, "", "")
        runCurrent()
        assertFalse(next.isCompleted)
        second.cancelAndJoin()
        assertFalse(next.await().first)
        assertEquals(2, sent.size)
    }

    @Test fun timeoutCancellationAndAccountChangeDiscardLateResults() = runTest {
        val tabs = MobileBrowserRequests(StandardTestDispatcher(testScheduler))
        bind(tabs)
        val old = async { tabs.open(owner, { true }) { url } }
        runCurrent()
        advanceTimeBy(26_000)
        runCurrent()
        assertTrue(old.isCompleted)
        assertFalse(old.await().first)
        tabs.receive(owner, sent.single(), true, url, "", "")
        val pending = CompletableDeferred<String>()
        var signedIn = true
        val changed = async { tabs.open(owner, { signedIn }) { pending.await() } }
        runCurrent()
        signedIn = false
        pending.complete(url)
        assertFalse(changed.await().first)
        assertEquals(1, sent.size)
        val cancelled = async { tabs.open(owner, { true }) { url } }
        runCurrent()
        cancelled.cancelAndJoin()
        assertEquals(2, sent.size)
        assertFalse(tabs.open(owner, { true }) { null }.first)
        assertEquals(2, sent.size)
    }

    @Test fun rejectedOrNonHttpsNavigationCannotReportSuccess() = runTest {
        val tabs = MobileBrowserRequests(StandardTestDispatcher(testScheduler))
        bind(tabs)
        for (target in listOf("http://example.org", "https://user@example.org/", "", url)) {
            val pending = async { tabs.open(owner, { true }) { url } }
            runCurrent()
            tabs.receive(owner, sent.last(), true, target, "", if (target == url) "load error" else "")
            assertFalse(pending.await().first)
        }
    }
}
