// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.os

import ai.sol.next.os.SolRuntimeInstall.Status
import ai.sol.next.os.SolRuntimeInstall.Step
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class SolBundledStartupTest {
    private val status = MutableStateFlow(Status(Step.HIDDEN))

    @Test fun automaticProbeWaitsForExitCheckAndSkipsProtectedStart() = runBlocking {
        val allowed = CompletableDeferred<Boolean>()
        var calls = 0
        val startup = BundledStartup(status) { calls++; null }
        val task = launch(start = CoroutineStart.UNDISPATCHED) { startup.warmUp { allowed.await() } }
        assertFalse(task.isCompleted)
        assertEquals(0, calls)
        assertEquals(Step.HIDDEN, status.value.step)
        allowed.complete(false)
        task.join()
        assertEquals(0, calls)
        assertEquals(Step.HIDDEN, status.value.step)
        assertTrue(startup.ensure())
        assertEquals(1, calls)
    }

    @Test fun normalLaunchStillPreparesRuntimeBeforeUserOpensChat() = runBlocking {
        var calls = 0
        val startup = BundledStartup(status) { calls++; null }
        startup.warmUp { true }
        assertEquals(1, calls)
        assertTrue(startup.ensure())
        assertEquals(1, calls)
    }

    @Test fun userOpenDoesNotWaitForSlowHistoryAndLateWarmupDoesNotReplayFailure() = runBlocking {
        val allowed = CompletableDeferred<Boolean>()
        var calls = 0
        val startup = BundledStartup(status) { if (++calls <= 2) "not ready" else null }
        val task = launch(start = CoroutineStart.UNDISPATCHED) { startup.warmUp { allowed.await() } }
        val manual = async(start = CoroutineStart.UNDISPATCHED) { startup.ensure() }
        assertTrue(manual.isCompleted)
        assertFalse(manual.await())
        assertEquals(2, calls)
        allowed.complete(true)
        task.join()
        assertEquals(2, calls)
        assertEquals(Step.RETRY, status.value.step)
        assertTrue(startup.ensure())
        assertEquals(3, calls)
    }

    @Test fun concurrentLaunchesShareOneRepairAndSubsequentLaunchesDoNotUnpack() = runBlocking {
        val calls = mutableListOf<Boolean>()
        val entered = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val startup = BundledStartup(status) { repair ->
            calls.add(repair)
            entered.complete(Unit)
            finish.await()
            if (repair) null else "stale link"
        }
        val attempts = List(8) { async { startup.ensure() } }
        entered.await()
        assertEquals(Step.BUSY, status.value.step)
        finish.complete(Unit)
        assertTrue(attempts.awaitAll().all { it })
        assertTrue(startup.ensure())
        assertEquals(listOf(false, true), calls)
        assertEquals(Status(Step.HIDDEN), status.value)
    }

    @Test fun failureExposesRetryWithoutLeakingExceptionDetails() = runBlocking {
        var attempts = 0
        val startup = BundledStartup(status) {
            if (++attempts <= 2) throw java.io.IOException("private-file-path")
            null
        }
        assertFalse(startup.ensure())
        assertEquals(2, attempts)
        assertEquals(Step.RETRY, status.value.step)
        assertFalse(status.value.text.contains("private-file-path"))
        assertTrue(startup.ensure())
        assertEquals(3, attempts)
        assertEquals(Step.HIDDEN, status.value.step)
    }

    @Test fun aFailedWarmupDoesNotQueueMultipleRepairLoops() = runBlocking {
        var attempts = 0
        val finish = CompletableDeferred<Unit>()
        val startup = BundledStartup(status) {
            attempts++
            finish.await()
            "broken"
        }
        val requests = List(5) { async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { startup.ensure() } }
        finish.complete(Unit)
        assertFalse(requests.awaitAll().any { it })
        assertEquals(2, attempts)
        assertEquals(Status(Step.RETRY, "broken"), status.value)
    }

    @Test fun cancelledProbeDoesNotRetryOrReportSuccess() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        var calls = 0
        val startup = BundledStartup(status) {
            calls++
            entered.complete(Unit)
            kotlinx.coroutines.awaitCancellation()
        }
        val task = launch { startup.ensure() }
        entered.await()
        task.cancelAndJoin()
        assertEquals(1, calls)
        assertEquals(Step.RETRY, status.value.step)
    }

    @Test fun desktopFailureWaitsForRetryWithoutForcingAToolRebuild() = runBlocking {
        val calls = mutableListOf<Boolean>()
        var installs = 0
        val startup = BundledStartup(status, prepareDesktop = {
            if (++installs == 1) "low space" else null
        }) { repair -> calls.add(repair); null }
        startup.warmUp { true }
        assertEquals(Status(Step.RETRY, "low space"), status.value)
        assertEquals(listOf(false), calls)
        assertTrue(startup.ensure())
        assertEquals(listOf(false, false), calls)
        assertEquals(Status(Step.HIDDEN), status.value)
    }

    @Test(timeout = 5000) fun desktopAndToolsStartTogetherButBothMustFinish() = runBlocking {
        val desktopStarted = CompletableDeferred<Unit>()
        val toolsStarted = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val calls = mutableListOf<Boolean>()
        var installs = 0
        val startup = BundledStartup(status, prepareDesktop = {
            installs++
            desktopStarted.complete(Unit)
            toolsStarted.await()
            finish.await()
            null
        }) { repair ->
            calls.add(repair)
            toolsStarted.complete(Unit)
            desktopStarted.await()
            if (repair) null else "rebuild"
        }
        val warm = launch { startup.warmUp { true } }
        val manual = async { startup.ensure() }
        desktopStarted.await()
        toolsStarted.await()
        assertFalse(manual.isCompleted)
        assertFalse(warm.isCompleted)
        assertEquals(Step.BUSY, status.value.step)
        finish.complete(Unit)
        warm.join()
        assertTrue(manual.await())
        assertEquals(1, installs)
        assertEquals(listOf(false, true), calls)
        assertEquals(Status(Step.HIDDEN), status.value)
    }

    @Test(timeout = 5000) fun failedToolsDrainTheDesktopInstallerBeforeRetry() = runBlocking {
        val started = CompletableDeferred<Unit>()
        var installs = 0
        var cleaned = false
        val startup = BundledStartup(status, prepareDesktop = {
            if (++installs == 1) {
                started.complete(Unit)
                try {
                    kotlinx.coroutines.awaitCancellation()
                } finally {
                    cleaned = true
                    status.value = Status(Step.BUSY, "last update")
                }
            }
            null
        }) {
            started.await()
            if (cleaned) null else "tools failed"
        }
        assertFalse(startup.ensure())
        assertTrue(cleaned)
        assertEquals(Status(Step.RETRY, "tools failed"), status.value)
        assertTrue(startup.ensure())
        assertEquals(2, installs)
        assertEquals(Status(Step.HIDDEN), status.value)
    }
}
