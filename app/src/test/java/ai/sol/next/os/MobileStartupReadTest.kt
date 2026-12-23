// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.os

import ai.sol.next.MobileSettingsStartup
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class MobileStartupReadTest {
    @Test fun slowSettingsLoadAllowsInputAndAServiceReconnect() = runBlocking {
        val caller = Thread.currentThread()
        val started = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        val store = Any()
        val settings = MobileSettingsStartup {
            assertNotSame(caller, Thread.currentThread())
            calls.incrementAndGet()
            started.complete(Unit)
            check(release.await(5, TimeUnit.SECONDS))
            store
        }
        val firstGuard = async(start = CoroutineStart.UNDISPATCHED) { settings.awaitLoaded() }
        assertEquals(0, calls.get())
        val startup = launch { settings.read.awaitReady() }
        withTimeout(5_000) {
            try {
                started.await()
                val ui = launch(start = CoroutineStart.UNDISPATCHED) { settings.read.awaitReady() }
                firstGuard.cancelAndJoin()
                val reconnected = async(start = CoroutineStart.UNDISPATCHED) { settings.awaitLoaded() }
                val input = async { Thread.currentThread() }
                assertSame(caller, input.await())
                assertFalse(settings.read.ready)
                assertFalse(reconnected.isCompleted)
                release.countDown()
                joinAll(startup, ui)
                assertSame(store, reconnected.await())
                assertSame(store, settings.awaitLoaded())
                assertEquals(1, calls.get())
            } finally {
                release.countDown()
            }
        }
    }

    @Test fun settingsObserversSurviveFailureUntilTheUiRetries() = runBlocking {
        val language = kotlinx.coroutines.flow.MutableStateFlow("ja")
        val calls = AtomicInteger()
        val settings = MobileSettingsStartup {
            if (calls.incrementAndGet() == 1) error("read failed")
            language
        }
        withTimeout(5_000) {
            val observer = async(start = CoroutineStart.UNDISPATCHED) { settings.awaitLoaded() }
            try {
                settings.read.awaitReady()
                fail("read failure must propagate")
            } catch (_: IllegalStateException) {
                assertFalse(settings.read.ready)
                assertFalse(observer.isCompleted)
            }
            settings.read.awaitReady()
            language.value = "en"
            assertSame(language, observer.await())
            assertEquals("en", settings.awaitLoaded().value)
            assertEquals(2, calls.get())
        }
    }

    @Test fun concurrentReadersShareInitializationOffTheCallerThread() = runBlocking {
        val calls = AtomicInteger()
        val caller = Thread.currentThread()
        val store = MobileStartupRead {
            assertNotSame(caller, Thread.currentThread())
            calls.incrementAndGet()
        }
        assertFalse(store.ready)
        List(16) { launch { store.awaitReady() } }.joinAll()
        store.awaitReady()
        assertTrue(store.ready)
        assertEquals(1, calls.get())
    }

    @Test fun aFailedReadCanRetryAndDoesNotPublishAnEmptyStore() = runBlocking {
        var calls = 0
        val store = MobileStartupRead { if (++calls == 1) error("read failed") }
        try {
            store.awaitReady()
            fail("read failure must propagate")
        } catch (_: IllegalStateException) {
            assertFalse(store.ready)
        }
        store.awaitReady()
        assertTrue(store.ready)
        assertEquals(2, calls)
    }

    @Test fun cancelledAccountCannotPublishItsResultToTheNextSession() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val allow = CountDownLatch(1)
        val store = MobileStartupRead {
            started.complete(Unit)
            check(allow.await(5, TimeUnit.SECONDS))
        }
        val delivered = mutableListOf<String>()
        val previous = launch { store.awaitReady(); delivered.add("old") }
        withTimeout(5_000) { started.await() }
        assertFalse(store.ready)
        previous.cancel()
        allow.countDown()
        previous.join()
        store.awaitReady()
        delivered.add("new")
        assertEquals(listOf("new"), delivered)
    }
}
