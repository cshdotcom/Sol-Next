// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import ai.sol.next.bg.SolMultiVirtualScreenPool
import ai.sol.next.bg.SolMultiVirtualScreenPool.SlotView
import ai.sol.next.bridge.MobileScreenSelection.*
import org.junit.Assert.*
import org.junit.Test
import kotlinx.coroutines.runBlocking

class MobileScreenSelectionTest {
    private val ready = SlotView("v7", 7, "虚拟屏 7", "待命", "", 12, "shell_vd", "idle", false, "")
    private val other = ready.copy(id = "v13", index = 13, displayId = 7)

    private fun choose(
        slots: List<SlotView>, screen: String = "", connected: Boolean = true, allowParallel: Boolean = false,
    ) = selectMobileScreen(slots, mobileScreenId(slots, screen), connected, allowParallel = allowParallel)

    @Test fun createOnlyFirstConnectedDisplayWhenNoTargetWasGiven() {
        assertEquals(CreateFirst, choose(emptyList()))
        assertTrue(choose(emptyList(), "v7") is Refused)
        assertTrue(choose(emptyList(), connected = false) is Refused)
        assertTrue(choose(listOf(ready), "7", connected = false) is Refused)
    }

    @Test fun aliasesFollowVisibleNumberAndNeverListPositionOrAndroidDisplayId() {
        val slots = listOf(other, ready)
        for (alias in listOf("v7", "7", "#7", "屏 7", "第7屏", "7号屏", "虚拟屏 #7", "Screen #7")) {
            assertEquals(alias, Use(ready), choose(slots, alias))
        }
        for (invalid in listOf("0", "1", "2", "12", "v1", "屏 7 和 13", "7a")) {
            assertTrue(invalid, choose(slots, invalid) is Refused)
        }
    }

    @Test fun selectionReusesAnIdleScreenAndOnlyCreatesTheExactNextSlot() {
        val clock = ready.copy(index = 1, id = "v1", status = "done", resultSummary = "timer")
        val initial = listOf(clock)
        val next = SolMultiVirtualScreenPool.nextIndex(1, 1)
        fun request(raw: String, online: Boolean = true) =
            selectMobileScreen(initial, mobileScreenId(initial, raw), online, next)
        assertEquals(Use(clock), request(""))
        assertEquals(Use(clock), request("1"))
        for (alias in listOf("2", "v2", "第2屏", "2号屏", "屏 2", "虚拟屏 #2", "virtual screen 2")) {
            assertEquals(alias, CreateNext(2), request(alias))
            assertTrue(request(alias, false) is Refused)
        }
        for (invalid in listOf("3", "0", "12", "v02", "2 3", "1号屏和2号屏")) {
            assertTrue(invalid, request(invalid) is Refused)
        }
        assertTrue(selectMobileScreen(initial, "v2", true, null) is Refused)
        assertEquals(CreateNext(1), selectMobileScreen(emptyList(), "v1", true, 1))
        assertEquals(CreateFirst, selectMobileScreen(emptyList(), "", true, 1))
    }

    @Test fun pendingAllocationCannotClaimAnExistingScreenOrSkipNumbers() {
        val pool = SolMultiVirtualScreenPool
        assertEquals(2, pool.nextIndex(1, 1, 2))
        assertNull(pool.nextIndex(2, 2, 2)) // UI created #2 during the Binder call
        assertNull(pool.nextIndex(1, 2, 2)) // #2 was already closed
        assertNull(pool.nextIndex(4, 9, 10))
        assertNull(pool.nextIndex(2, Int.MAX_VALUE))
        assertEquals(10, pool.nextIndex(3, 9, 10))
        val old = ready.copy(id = "v1", index = 1, status = "running", taskActive = true)
        assertTrue(selectMobileScreen(listOf(old), "", true) is Refused)
        assertTrue(selectMobileScreen(listOf(old), "v1", true, 2) is Refused)
        assertEquals(CreateNext(2), selectMobileScreen(listOf(old), "v2", true, 2))
        assertTrue(selectMobileScreen(listOf(old), "v2", true, 3) is Refused)
    }

    @Test fun automaticDispatchUsesFreeScreensBesideBusyTasksAndCreatesOnlyWithinCapacity() {
        val busy = other.copy(status = "running", taskActive = true)
        val paused = other.copy(status = "paused")
        val free = ready.copy(index = 8, id = "v8", displayId = 8)
        assertTrue(choose(listOf(busy, free)) is Refused)
        assertEquals(Use(free), choose(listOf(busy, free), allowParallel = true))
        assertEquals(Use(free), choose(listOf(paused, free), allowParallel = true))
        assertEquals(CreateNext(9), selectMobileScreen(listOf(busy, paused), "", true, 9, allowParallel = true))
        assertTrue(selectMobileScreen(listOf(busy.copy(index = 9)), "", true, 9) is Refused)
        assertTrue(selectMobileScreen(listOf(busy, paused), "", true) is Refused)
        assertTrue(selectMobileScreen(listOf(busy, paused), "v9", true, 10) is Refused)
    }

    @Test fun automaticSelectionSkipsUnavailableScreensAndNeverRedirectsAnExplicitTarget() {
        val dead = other.copy(backendMode = "worker_screen", displayId = -13)
        val secure = other.copy(isSecureProtected = true)
        for (blocked in listOf(dead, secure, other.copy(humanTakeover = true))) {
            assertEquals(Use(ready), choose(listOf(blocked, ready)))
            assertTrue(choose(listOf(blocked, ready), "13") is Refused)
        }
        val unavailable = choose(listOf(dead, ready.copy(isSecureProtected = true))) as Refused
        assertTrue(unavailable.reason.contains("未连接"))
        assertTrue(unavailable.reason.contains("受保护"))
    }

    @Test fun aSingleNaturalRequestChoosesTheSameIdleDisplayAcrossGridReorders() {
        val finished = ready.copy(index = 1, id = "v1", status = "done", resultSummary = "保留之前结果")
        val manual = ready.copy(index = 2, id = "v2", status = "human_takeover", humanTakeover = true)
        val secure = ready.copy(index = 3, id = "v3", isSecureProtected = true)
        val slots = listOf(other, finished, manual, secure, ready)
        assertEquals(Use(ready), choose(slots))
        assertEquals(Use(ready), choose(slots.reversed()))
        assertEquals(Use(other), choose(slots, "13"))
        assertEquals(Use(finished), choose(listOf(finished)))
        assertTrue(choose(slots, "2") is Refused)
        assertTrue(choose(slots, "3") is Refused)
    }

    @Test fun runningOrPausedTasksRemainUntouchedWhileAvailableScreensCanBeScheduled() {
        val running = other.copy(status = "running", taskActive = true)
        val spare = ready.copy(index = 8, id = "v8", displayId = 8)
        for (busy in listOf(running, running.copy(status = "human_takeover", humanTakeover = true),
            running.copy(isSecureProtected = true), other.copy(status = "paused"), other.copy(waitingForConfirmation = true))) {
            for (slots in listOf(listOf(busy, ready), listOf(spare, ready, busy))) {
                assertEquals(Use(ready), choose(slots, allowParallel = true))
                assertEquals(Use(ready), choose(slots, "v7"))
                assertTrue(choose(slots, "v13") is Refused)
            }
        }
    }

    private val lost = ready.copy(backendMode = "worker_screen", displayId = -7, previewEpoch = 5)
    private val fresh = ready.copy(previewEpoch = 6)

    @Test fun newBackgroundRequestRestoresOneIdleScreenOnlyWhenNeeded() = runBlocking {
        val second = other.copy(backendMode = "worker_screen", displayId = -13, previewEpoch = 3)
        val requests = mutableListOf<SlotView>()
        suspend fun pick(slots: List<SlotView>, id: String = "") =
            selectMobileScreenForTask(slots, id, true) { missing ->
                requests += missing
                listOf(fresh, other.copy(previewEpoch = 4))
            }
        assertEquals(Use(other), pick(listOf(lost, other)))
        assertTrue(requests.isEmpty())
        assertEquals(Use(fresh), pick(listOf(second, lost)))
        assertEquals(Use(fresh), pick(listOf(lost, other), "v7"))
        assertEquals(listOf(lost, lost), requests)
    }

    @Test fun noRestoreForClosedWorkerOnlyBusyOrMismatchedScreens() = runBlocking {
        suspend fun checkRefused(slots: List<SlotView>, id: String = "", online: Boolean = true) {
            assertTrue(selectMobileScreenForTask(slots, id, online) {
                error("unexpected restoration")
            } is Refused)
        }
        checkRefused(emptyList(), "v7")
        checkRefused(listOf(lost), "v13")
        checkRefused(listOf(lost), online = false)
        assertTrue(selectMobileScreenForTask(listOf(lost, other.copy(taskActive = true)), "", true) {
            listOf(fresh, other.copy(taskActive = true))
        } is Refused)
        assertEquals(Use(fresh), selectMobileScreenForTask(
            listOf(lost, other.copy(taskActive = true)), "", true, allowParallel = true,
        ) { listOf(fresh, other.copy(taskActive = true)) })
        for (blocked in listOf(lost.copy(previewEpoch = 0), lost.copy(waitingForConfirmation = true),
            lost.copy(humanTakeover = true), lost.copy(isSecureProtected = true), lost.copy(status = "paused"),
            lost.copy(status = "running"), lost.copy(taskActive = true))) checkRefused(listOf(blocked), "v7")
    }

    @Test fun inFlightRestoreNeverRedirectsOrClaimsAChangedTask() = runBlocking {
        for (after in listOf(null, emptyList(), listOf(other), listOf(fresh.copy(controlEpoch = 9)),
            listOf(fresh.copy(status = "done")), listOf(fresh.copy(previewEpoch = 5)),
            listOf(fresh.copy(task = "new")), listOf(fresh.copy(humanTakeover = true)))) {
            assertTrue(selectMobileScreenForTask(listOf(lost), "", true) { after } is Refused)
        }
        assertEquals(Use(fresh), selectMobileScreenForTask(listOf(lost), "", true, allowParallel = true) {
            listOf(fresh, other.copy(taskActive = true))
        })
    }
}
