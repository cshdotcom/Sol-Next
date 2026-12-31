// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.bg.SolMultiVirtualScreenPool.PoolSnapshot
import ai.sol.next.bg.SolMultiVirtualScreenPool.SlotView
import ai.sol.next.bridge.MobileComputerUseShare
import ai.sol.next.canvas.orbit.allowOverviewFrame
import ai.sol.next.canvas.orbit.overviewStatus
import ai.sol.next.canvas.orbit.overviewTitle
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.snapshots.SnapshotStateObserver
import org.junit.Assert.*
import org.junit.Test

class MobileChatPreviewTest {
    @Test fun verticalDraftMotionInvalidatesOnlyThePreviewAreaWhileAvailabilityIsStable() {
        val geometry = mutableStateOf(ComposerSpace.measured(0f, 1f, .1f, .75f, true))
        val preview = ChatPreviewBounds(geometry)
        val observer = SnapshotStateObserver { it() }
        var visibilityChanges = 0
        var areaChanges = 0
        val changes: (String) -> Unit = { if (it == "mount") visibilityChanges++ else areaChanges++ }
        fun observe() {
            observer.observeReads("mount", changes) { preview.available }
            observer.observeReads("area", changes) { preview.area }
        }
        observer.start()
        try {
            observe()
            repeat(120) { idx ->
                geometry.value = geometry.value.copy(bottom = .74f - idx * .002f)
                Snapshot.sendApplyNotifications()
                observe()
            }
            assertEquals(0, visibilityChanges)
            assertEquals(120, areaChanges)
            geometry.value = geometry.value.copy(left = .1f, right = .9f)
            Snapshot.sendApplyNotifications()
            assertEquals(120, areaChanges)
            geometry.value = geometry.value.copy(available = false)
            Snapshot.sendApplyNotifications()
            assertEquals(1, visibilityChanges)
            assertFalse(preview.available)
        } finally {
            observer.stop()
            observer.clear()
        }
    }

    @Test fun dragDeduplicatesExactSourcesWithinOneBatchOnly() {
        val a = "content://photos/1/same.jpg"
        val b = "content://photos/2/same.jpg"
        val ordered = listOf(a, b, "$a?revision=2")
        assertEquals(ordered, mobileShareSources(listOf(a, a, b, a, "$a?revision=2", b)))
        assertEquals(ordered, mobileShareSources(ordered))
        assertEquals(listOf(a), mobileShareSources(List(20) { a }))
        assertThrows(IllegalArgumentException::class.java) { mobileShareSources(List(21) { a }) }
        assertThrows(IllegalArgumentException::class.java) { mobileShareSources(emptyList<String>()) }
    }

    @Test fun standbyKeepsNewChatVisibleWithoutHidingLiveControls() {
        val ready = listOf(MobileScreen(12, "v1", false))
        assertFalse(showChatPreview(ready, "/", tasks = false, live = false))
        assertFalse(showChatPreview(ready, "", tasks = false, live = false))
        assertTrue(showChatPreview(ready, "/", tasks = false, live = true))
        assertTrue(showChatPreview(ready, "/thread/abc", tasks = false, live = false))
        assertTrue(showChatPreview(ready + MobileScreen(13, "v2", true), "/", tasks = false, live = false))
        assertFalse(showChatPreview(ready, "/", tasks = true, live = true))
        assertFalse(showChatPreview(emptyList(), "/", tasks = false, live = true))
    }

    private val slot = SlotView(
        id = "v1", index = 1, title = "虚拟屏 1", task = "打开地图", appPkg = "sample.maps",
        displayId = 12, backendMode = "shell_vd", status = "running", humanTakeover = false,
        lastStep = "正在启动", previewEpoch = 6, controlEpoch = 9, contentReady = true,
    )

    private fun pool(vararg slots: SlotView) =
        PoolSnapshot(visible = false, activeCount = slots.count { it.status == "running" }, slots = slots.toList())

    @Test fun chatGeometryKeepsKeyboardLimitsAndNarrowWindowTransitions() {
        fun bounds(x: Float, right: Float, top: Float = .1f, bottom: Float = .8f) =
            ComposerSpace.measured(x, right, top, bottom, true)
        val original = bounds(0f, 1f)
        val narrower = bounds(.3f, .9f)
        assertNotEquals(original, narrower)
        assertEquals(original.chatPreviewSpace(), narrower.chatPreviewSpace())
        assertFalse(bounds(.4f, .6f).chatPreviewSpace().available)
        assertFalse(bounds(0f, 1f, .3f, .37f).chatPreviewSpace().available)
        assertNotEquals(original, bounds(.2f, 1f, top = .22f).chatPreviewSpace())
        assertNotEquals(original, bounds(0f, .8f, bottom = .6f).chatPreviewSpace())
        assertFalse(original.copy(available = false).chatPreviewSpace().available)
    }

    @Test fun previewsOnlyIgnoreProgressAndFrameCounters() {
        val tick = slot.copy(frameVersion = 8, logVersion = 2, updatedAtMs = 55,
            lastStep = "滑动", resultSummary = "结果", statusBanner = "处理中")
        assertTrue(sameChatPreviewControls(slot, tick))
        assertTrue(sameChatPreviewControls(null, null))
        assertFalse(sameChatPreviewControls(null, slot))
        assertFalse(sameChatPreviewControls(slot, null))
        for (change in listOf(
            slot.copy(id = "v2"), slot.copy(index = 2), slot.copy(title = "屏幕 2"),
            slot.copy(task = "替换任务"), slot.copy(appPkg = "new.app"), slot.copy(displayId = 55),
            slot.copy(backendMode = "worker_screen"), slot.copy(status = "done"),
            slot.copy(humanTakeover = true), slot.copy(frameWidth = 300), slot.copy(frameHeight = 800),
            slot.copy(inputWidth = 400), slot.copy(inputHeight = 960), slot.copy(previewEpoch = 7),
            slot.copy(controlEpoch = 11), slot.copy(taskActive = true), slot.copy(muted = true),
            slot.copy(audioNotice = "audio"), slot.copy(isSecureProtected = true), slot.copy(contentReady = false),
            slot.copy(acceptsGuidance = false), slot.copy(waitingForConfirmation = true),
        )) {
            assertNotEquals(slot.previewControls(), change.previewControls())
            assertFalse(sameChatPreviewControls(slot, change))
            assertFalse(sameChatPreviewControls(change, slot))
        }
    }

    @Test fun fourScreenBurstsAreFilteredBeforeBuildingUiLists() {
        val slots = (1..4).map { slot.copy(id = "v$it", displayId = 10 + it, index = it, taskActive = true) }
        val base = pool(*slots.toTypedArray())
        repeat(4096) { n ->
            val progress = base.copy(slots = slots.map {
                it.copy(frameVersion = n.toLong(), logVersion = n.toLong(), lastStep = "progress-$n")
            })
            assertTrue(sameChatScreenInputs(base, progress))
            assertTrue(sameChatStopInputs(base, progress))
            assertTrue(sameChatPreviewControls(base.slots[2], progress.slots[2]))
        }
        assertFalse(sameChatScreenInputs(base, base.copy(slots = slots.reversed())))
        assertFalse(sameChatStopInputs(base, base.copy(slots = slots.reversed())))
        assertFalse(sameChatScreenInputs(base, pool()))
        assertFalse(sameChatStopInputs(base, pool()))
    }

    @Test fun noScreenOrStopChangeIsDiscardedWhenTargetsAreReused() {
        val running = slot.copy(taskActive = true)
        val lost = running.copy(backendMode = "worker_screen", displayId = -1)
        val rows = listOf(
            running, lost, lost.copy(previewEpoch = 0), running.copy(controlEpoch = 77),
            running.copy(previewEpoch = 8), running.copy(index = 2), running.copy(id = "v2"),
            running.copy(task = "new task"), running.copy(displayId = 99), running.copy(displayId = 0),
            running.copy(humanTakeover = true, status = "human_takeover"),
            running.copy(status = "idle", taskActive = false), running.copy(taskActive = false),
        )
        for (old in rows) for (new in rows) {
            val a = pool(old)
            val b = pool(new)
            if (sameChatStopInputs(a, b)) assertTrue(sameStopTargets(mobileStopTargets(a), mobileStopTargets(b)))
            if (sameChatScreenInputs(a, b)) for (main in listOf(null, 12, 333)) {
                assertEquals(mobileScreenChoices(main, true, a), mobileScreenChoices(main, true, b))
            }
        }
    }

    @Test fun stopsIncludeAllRunningScreensEvenWhenPinnedElsewhereOrWaitingForUser() {
        val running = slot.copy(taskActive = true)
        val manual = running.copy(id = "v2", index = 2, displayId = 13, humanTakeover = true, status = "human_takeover")
        val awaiting = running.copy(id = "v3", index = 3, displayId = 14, isSecureProtected = true,
            contentReady = false, lastStep = "等待确认")
        val idle = running.copy(id = "v4", index = 4, displayId = 15, taskActive = false, status = "done")
        val all = pool(running, manual, awaiting, idle)
        assertEquals("v4", chooseChatScreen(mobileScreenChoices(null, false, all), "v4@15", null)?.slotId)
        assertEquals(listOf(running, manual, awaiting), mobileStopTargets(all))
        assertTrue(mobileStopTargets(pool(slot, manual.copy(taskActive = false), idle)).isEmpty())
    }

    @Test fun stopSurvivesLostDisplayButCannotTargetPhysicalOrUnprovisionedWorkers() {
        val active = slot.copy(taskActive = true)
        val lost = active.copy(displayId = -1, backendMode = "worker_screen")
        assertEquals(listOf(lost), mobileStopTargets(pool(lost, lost.copy(previewEpoch = 0),
            active.copy(displayId = 0), active.copy(displayId = -1))))
        assertFalse(sameStopTargets(listOf(lost), listOf(active)))
    }

    @Test fun stopIdentityIgnoresProgressButNeverRetargetsAnotherTask() {
        val active = slot.copy(taskActive = true)
        assertTrue(sameStopTargets(listOf(active), listOf(active.copy(frameVersion = 32, lastStep = "新进展"))))
        for (next in listOf(active.copy(id = "v2"), active.copy(index = 2), active.copy(displayId = 22),
            active.copy(previewEpoch = 7), active.copy(controlEpoch = 10), active.copy(task = "换任务"),
            active.copy(humanTakeover = true, status = "human_takeover"), active.copy(taskActive = false))) {
            assertFalse(sameStopTargets(listOf(active), listOf(next)))
        }
        assertFalse(sameStopTargets(listOf(active), emptyList()))
    }

    @Test fun missingOffscreenAccessNeverFallsBackToThePhysicalScreen() {
        val unavailable = pool(
            slot.copy(displayId = 0), slot.copy(displayId = -1),
            slot.copy(backendMode = "worker_screen"),
        )
        for (mainId in listOf(null, 0, -1)) {
            val screens = mobileScreenChoices(mainId, true, unavailable)
            assertTrue(screens.isEmpty())
            assertNull(chooseChatScreen(screens, "v1@12", "v1"))
        }
    }

    @Test fun hiddenWallStillOffersEachRealDisplayOnceAndKeepsTaskState() {
        val paused = slot.copy(id = "v2", displayId = 13, status = "human_takeover",
            humanTakeover = true, taskActive = true)
        val screens = mobileScreenChoices(8, false, pool(
            slot.copy(id = "other", displayId = 8), slot, slot.copy(id = "duplicate"), paused,
        ))
        assertEquals(listOf(MobileScreen(8, null, false), MobileScreen(12, "v1", true),
            MobileScreen(13, "v2", true)), screens)
    }

    @Test fun pinWinsUntilReconnectThenBusyMainAndLastTaskTakePriority() {
        val main = MobileScreen(8, null, true)
        val first = MobileScreen(12, "v1", true)
        val last = MobileScreen(13, "v2", true)
        val pinned = MobileScreen(14, "v3", false)
        val screens = listOf(main, first, last, pinned)
        assertEquals(pinned, chooseChatScreen(screens, pinned.key, "v2"))
        val reconnected = listOf(main, first, last, pinned.copy(displayId = 15))
        assertEquals(main, chooseChatScreen(reconnected, pinned.key, "v2"))
        assertEquals(last, chooseChatScreen(reconnected.drop(1), pinned.key, "v2"))
        assertEquals(last.copy(busy = false), chooseChatScreen(screens.map { it.copy(busy = false) }, null, "v2"))
    }

    @Test fun progressAndOneAutomaticTakeoverKeepTheGesture() {
        assertTrue(slot.copy(frameVersion = 15, logVersion = 4, lastStep = "地图已打开").isSamePipGesture(slot))
        val manual = slot.copy(status = "human_takeover", humanTakeover = true, controlEpoch = 10)
        assertTrue(manual.isSamePipGesture(slot))
        assertTrue(manual.isSamePipGesture(manual))
        assertFalse(manual.copy(controlEpoch = 11).isSamePipGesture(slot))
        assertFalse(slot.copy(controlEpoch = 11).isSamePipGesture(manual))
    }

    @Test fun pickerUsesEachOffscreenDisplayOnceAndCannotSelectAReplacement() {
        val slots = (1..4).map { n ->
            slot.copy(id = "v$n", index = n, displayId = 10 + n)
        }
        val snapshot = pool(*slots.toTypedArray())
        val options = mobileScreenChoices(null, false, snapshot)
        assertEquals(slots, options.map { it.chatSlot(snapshot) })
        val selected = options.last()
        assertNull(selected.chatSlot(pool(slots.last().copy(displayId = 27))))
        assertNull(selected.chatSlot(pool(slots.last().copy(id = "v5"))))
        assertNull(selected.chatSlot(pool(slots.last().copy(backendMode = "worker_screen"))))
        assertNull(MobileScreen(0, "v4", true).chatSlot(pool(slots.last().copy(displayId = 0))))
    }

    @Test fun overviewAllowsProgressButNeverPaintsAnotherTaskOrProtectedDisplay() {
        assertTrue(slot.allowOverviewFrame(slot.copy(lastStep = "页面已打开", frameVersion = 50, logVersion = 15)))
        assertFalse(slot.allowOverviewFrame(null))
        for (changed in listOf(
            slot.copy(id = "v2"), slot.copy(displayId = 13), slot.copy(backendMode = "worker_screen"),
            slot.copy(task = "另一项任务"), slot.copy(controlEpoch = 10), slot.copy(previewEpoch = 7),
            slot.copy(frameWidth = 640, frameHeight = 360), slot.copy(isSecureProtected = true),
            slot.copy(contentReady = false), slot.copy(humanTakeover = true),
        )) {
            assertFalse(slot.allowOverviewFrame(changed))
            assertFalse(changed.allowOverviewFrame(slot))
        }
    }

    @Test fun overviewShowsRealStepsWithoutTypedValuesOrEstimatedPercentages() {
        val typing = slot.copy(lastStep = "第 2/30 步 · 输入「私密文字」")
        assertEquals("第 2 步", typing.overviewStatus())
        assertEquals("系统保护", typing.copy(isSecureProtected = true).overviewStatus())
        assertEquals("重连中", typing.copy(displayId = -1).overviewStatus())
        assertEquals("手动操控", typing.copy(humanTakeover = true).overviewStatus())
        assertEquals("已完成", typing.copy(status = "done").overviewStatus())
        assertEquals("待核验", typing.copy(status = "incomplete").overviewStatus())
        assertEquals("打开地图", typing.overviewTitle())
        assertEquals("sample.maps", typing.copy(task = "虚拟屏 #1 待命").overviewTitle())
    }

    @Test fun passiveMirrorYieldsToThisDownAndNeverReplaysAClick() {
        val idle = slot.copy(status = "idle", frameWidth = 720, frameHeight = 800, inputWidth = 720, inputHeight = 800)
        val mirror = MobileComputerUseShare.State("account", "chat", idle, mirror = true) { true }
        val manual = idle.copy(status = "human_takeover", humanTakeover = true, controlEpoch = 10)
        val gesture = PipSlotGesture()
        val calls = mutableListOf<String>()
        assertEquals(PipSlotGesture.Result.QUEUED, gesture.offer(idle, idle, mirror, mirror,
            intArrayOf(SOL_MULTI_TOUCH_DOWN), { calls.add("down") }, { calls.add("stop") }))
        // UP can arrive before Compose catches up with the new owner.
        assertTrue(gesture.canCancel(manual))
        assertEquals(PipSlotGesture.Result.QUEUED, gesture.offer(idle, manual, mirror, null,
            intArrayOf(SOL_MULTI_TOUCH_UP), { calls.add("up") }, { fail() }))
        assertFalse(gesture.canCancel(manual))
        assertEquals(listOf("down", "stop", "up"), calls)
    }

    @Test fun computerOwnerReplacementOrRejectedDownCannotGenerateLaterInput() {
        val idle = slot.copy(status = "idle")
        val mirror = MobileComputerUseShare.State("account", "chat", idle, mirror = true) { true }
        val replacement = MobileComputerUseShare.State("account", "chat", idle, mirror = true) { true }
        val control = MobileComputerUseShare.State("account", "chat", idle) { true }
        for ((seen, current) in listOf(mirror to replacement, mirror to null, control to control,
            null to control, mirror to mirror)) {
            val gesture = PipSlotGesture()
            var attempts = 0
            fun offer(state: Int) = gesture.offer(idle, idle, seen, current, intArrayOf(state),
                { attempts++; false }, { fail("never revoke another lease") })
            assertEquals(PipSlotGesture.Result.REJECTED, offer(SOL_MULTI_TOUCH_DOWN))
            assertEquals(PipSlotGesture.Result.DROPPED, offer(SOL_MULTI_TOUCH_MOVE))
            assertEquals(PipSlotGesture.Result.DROPPED, offer(SOL_MULTI_TOUCH_UP))
            assertEquals(if (seen === mirror && current === mirror) 1 else 0, attempts)
            // A new physical contact still works.
            assertEquals(PipSlotGesture.Result.QUEUED, gesture.offer(idle, idle, null, null,
                intArrayOf(SOL_MULTI_TOUCH_DOWN), { true }, { fail() }))
        }
    }

    @Test fun staleViewsAndOrphanedMovesCannotAcquireAController() {
        for (shown in listOf(slot.copy(isSecureProtected = true), slot.copy(contentReady = false),
            slot.copy(controlEpoch = 8), slot.copy(frameWidth = 720))) {
            assertEquals(PipSlotGesture.Result.REJECTED, PipSlotGesture().offer(shown, slot, null, null,
                intArrayOf(SOL_MULTI_TOUCH_DOWN), { error("stale frame") }, { fail() }))
        }
        for (state in listOf(SOL_MULTI_TOUCH_MOVE, SOL_MULTI_TOUCH_UP, SOL_MULTI_TOUCH_CANCEL)) {
            assertEquals(PipSlotGesture.Result.REJECTED, PipSlotGesture().offer(slot, slot, null, null,
                intArrayOf(state), { error("missing DOWN") }, { fail() }))
        }
    }

    @Test fun updatedCallbacksNeverRedirectAnUpIntoANewTaskOrGeometry() {
        val manual = slot.copy(status = "human_takeover", humanTakeover = true, controlEpoch = 10)
        for (next in listOf(manual.copy(inputWidth = 322), manual.copy(frameHeight = 799),
            manual.copy(appPkg = "new.app"), manual.copy(previewEpoch = 15), manual.copy(controlEpoch = 12),
            manual.copy(task = "new task"), manual.copy(isSecureProtected = true), slot)) {
            val gesture = PipSlotGesture()
            assertEquals(PipSlotGesture.Result.QUEUED, gesture.offer(slot, slot, null, null,
                intArrayOf(SOL_MULTI_TOUCH_DOWN), { true }, { fail() }))
            val sameLease = next.humanTakeover && next.controlEpoch == manual.controlEpoch &&
                next.previewEpoch == manual.previewEpoch
            assertEquals(sameLease, gesture.canCancel(next))
            assertEquals(PipSlotGesture.Result.INTERRUPTED, gesture.offer(next, next, null, null,
                intArrayOf(SOL_MULTI_TOUCH_UP), { error("never redirect") }, { fail() }))
        }
    }

    @Test fun protectedContentTaskChangesAndDisplayReplacementCancelOldTouches() {
        for (changed in listOf(
            slot.copy(isSecureProtected = true), slot.copy(contentReady = false),
            slot.copy(backendMode = "worker_screen"), slot.copy(id = "v2"),
            slot.copy(displayId = 23), slot.copy(previewEpoch = 7),
            slot.copy(status = "done"), slot.copy(task = "打开日历"), slot.copy(controlEpoch = 10),
        )) assertFalse(changed.toString(), changed.isSamePipGesture(slot))
    }

    @Test fun sharedNamesRemovePathAndControlCharactersAndDisambiguateDuplicates() {
        assertEquals("1-file", mobileShareName("", 0))
        assertEquals("2-file", mobileShareName("...", 1))
        assertEquals("3-_方案_1_图_.txt", mobileShareName("../方案 1\\图?.txt..", 2))
        assertEquals("4-a_b", mobileShareName("a\u0000b", 3))
        assertNotEquals(mobileShareName("x.pdf", 0), mobileShareName("x.pdf", 1))
    }

    @Test fun nameLimitKeepsTheExtensionAndTheLastPartOfLongNames() {
        val exact = "x".repeat(60) + ".pdf"
        assertEquals("1-$exact", mobileShareName(exact, 0))
        val suffix = "20261215-final.pdf"
        assertEquals("20-" + "x".repeat(44) + "_" + suffix, mobileShareName("x".repeat(47) + suffix, 19))
    }
}
