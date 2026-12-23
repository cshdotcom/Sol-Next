// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.os.MobileStartupRead
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class MobileActivityStartupTest {
    @Test fun coldReadDoesNotBlockCallerAndWarmActivityReusesIt() = runBlocking {
        val ui = Thread.currentThread()
        val count = AtomicInteger()
        val store = MobileStartupRead {
            assertNotSame(ui, Thread.currentThread())
            count.incrementAndGet()
        }
        val first = MobileActivityStartup(store)
        val ready = CompletableDeferred<Unit>()
        first.preload(this)
        first.resume(this) {
            assertSame(ui, Thread.currentThread())
            ready.complete(Unit)
        }
        withTimeout(5000) { ready.await() }
        first.pause()
        val next = MobileActivityStartup(store)
        var warm = false
        next.preload(this)
        next.resume(this) { warm = true }
        assertTrue(warm)
        assertEquals(1, count.get())
    }

    @Test fun pauseDropsStaleHostAndNextResumeReceivesPendingWork() = runBlocking {
        val release = CountDownLatch(1)
        val started = CountDownLatch(1)
        val store = MobileStartupRead {
            started.countDown()
            check(release.await(5, TimeUnit.SECONDS))
        }
        val activity = MobileActivityStartup(store)
        val events = mutableListOf<String>()
        activity.preload(this)
        assertTrue(started.await(5, TimeUnit.SECONDS))
        activity.resume(this) { events += "old" }
        kotlinx.coroutines.yield()
        activity.pause()
        release.countDown()
        store.awaitReady()
        activity.resume(this) { events += "current" }
        kotlinx.coroutines.yield()
        assertEquals(listOf("current"), events)
    }

    @Test fun failedReadIsRetryableAndCannotTriggerHostCallbacks() {
        val attempts = AtomicInteger()
        val read = MobileStartupRead { if (attempts.incrementAndGet() == 1) error("read failed") }
        val activity = MobileActivityStartup(read)
        var updates = 0
        runBlocking { activity.resume(this) { updates++ } }
        assertFalse(read.ready)
        assertEquals(0, updates)
        runBlocking { activity.resume(this) { updates++ } }
        assertTrue(read.ready)
        assertEquals(1, updates)
    }

    @Test fun keyboardTargetIsOnlyUsedBySupportedMobileVersions() {
        for (sdk in 29..37) {
            assertEquals(sdk >= 30, useLoginImeTarget(true, sdk))
            assertFalse(useLoginImeTarget(false, sdk))
        }
    }

    @Test fun marginsKeepTheOriginalFoldAndPhoneBreakpoint() {
        assertEquals(18, loginGutterDp(320f))
        assertEquals(18, loginGutterDp(364.9f))
        assertEquals(26, loginGutterDp(365f))
        assertEquals(26, loginGutterDp(640f))
    }

    @Test fun dialingPrefixAdaptsToCompositionAndPasteWithoutEditingTheText() {
        for (id in listOf("", "0", "187 0000", "１８７", "٣٤٥")) assertTrue(showLoginDialCode(id))
        for (id in listOf("  +86", "+1 111", "你", "n", "nǐ", "name@site", "1@")) assertFalse(showLoginDialCode(id))
    }
}
