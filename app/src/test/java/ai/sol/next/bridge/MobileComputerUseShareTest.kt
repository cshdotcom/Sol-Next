// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import ai.sol.next.bg.SolMultiVirtualScreenPool.SlotView
import ai.sol.next.canvas.mobileShareThread
import ai.sol.next.core.hyper.SolBuilderModelSelector.CandidateModel
import ai.sol.next.core.hyper.SolBuilderModelSelector.SelectedBuilderRoute
import ai.sol.next.core.net.SolMeshClient.PrimaryRouteSnapshot
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MobileComputerUseShareTest {
    private val slot = SlotView(
        id = "s", index = 1, title = "Demo", task = "standby", appPkg = "example.demo",
        displayId = 12, backendMode = "shell_vd", status = "human_takeover", humanTakeover = true,
        lastStep = "", previewEpoch = 5, controlEpoch = 2, contentReady = true,
    )
    private fun session() = MobileComputerUseShare.State("alice@1", "abc-123", slot) { true }
    private val snapshot = PrimaryRouteSnapshot("https://first.invalid/v1", "", "gemini-test", "openai_chat")
    private fun chosen(route: PrimaryRouteSnapshot = snapshot, profile: String = "main") = SelectedBuilderRoute(
        CandidateModel(profile, route.model, route.baseUrl, route.model, route.apiKey, route.protocol),
        route, "high", false, 0,
    )

    @Test fun onlyTheMountedComputerLeaseCanBeYieldedForAFreshRead() {
        val grant = MobileComputerUseShare.State("alice@1", "abc-123", slot, recipient = chosen()) { true }
        val shown = MobileComputerUseShare.Preview("alice@1", "abc-123", slot.id,
            slot.displayId, slot.previewEpoch, slot.appPkg)
        fun eligible(screen: String = "", live: SlotView? = slot, owner: String = grant.owner,
                     thread: String = grant.threadId, route: SelectedBuilderRoute? = chosen(),
                     preview: MobileComputerUseShare.Preview? = shown,
                     state: MobileComputerUseShare.State = grant) =
            state.mayYieldRead(owner, thread, screen, route, preview, live)
        assertTrue(eligible())
        assertTrue(eligible("1"))
        assertTrue(eligible(slot.id))
        assertFalse(eligible("2"))
        assertFalse(eligible(thread = "other"))
        assertFalse(eligible(owner = "bob"))
        assertFalse(eligible(route = chosen(profile = "other")))
        assertFalse(eligible(preview = null))
        assertFalse(eligible(preview = shown.copy(generation = 1)))
        assertFalse(eligible(live = slot.copy(controlEpoch = slot.controlEpoch + 1)))
        assertFalse(eligible(live = slot.copy(isSecureProtected = true)))
        assertFalse(eligible(live = slot.copy(taskActive = true)))
        assertFalse(eligible(live = slot.copy(appPkg = "other")))
        assertFalse(eligible(state = MobileComputerUseShare.State("alice@1", "abc-123", slot,
            mirror = true, recipient = chosen()) { true }))
    }

    @Test fun sameThreadDoesNotTransferMcpOrNativeLeaseToAnotherRoute() {
        assertFalse(session().acceptsRoute(chosen(), primary = true))
        for (native in listOf(false, true)) {
            val grant = MobileComputerUseShare.State("alice@1", "abc-123", slot,
                nativeOnly = native, recipient = chosen()) { true }
            assertTrue(grant.belongsTo("alice@1", "abc-123"))
            assertTrue(grant.acceptsRoute(chosen(), primary = true))
            assertFalse(grant.acceptsRoute(chosen(), primary = false))
            assertFalse(grant.acceptsRoute(null, primary = true))
            assertFalse(grant.acceptsRoute(chosen(profile = "other"), primary = true))
            for (other in listOf(snapshot.copy(model = "other"), snapshot.copy(apiKey = "rotated"),
                snapshot.copy(baseUrl = "https://second.invalid/v1"), snapshot.copy(protocol = "gemini"))) {
                assertFalse(grant.acceptsRoute(chosen(other), primary = true))
            }
        }
    }

    @Test fun routeChangeRevokesExistingLeaseWithoutWaitingForAnotherTool() = runTest {
        var selected = chosen()
        val grant = MobileComputerUseShare.State("alice@1", "abc-123", slot, liveRoute = selected) { true }
        val guard = async {
            MobileComputerUseShare.awaitRevocation(MutableStateFlow(true)) {
                grant.acceptsRoute(selected, primary = true)
            }
        }
        runCurrent()
        assertTrue(guard.isActive)
        selected = chosen(snapshot.copy(baseUrl = "https://second.invalid/v1"))
        advanceTimeBy(1_001L)
        assertTrue(guard.isCompleted)
        guard.await()
    }

    @Test fun onlyTheMountedForegroundChatAndSameIdleGenerationCanAutoConnect() {
        val shown = MobileComputerUseShare.Preview("alice@1", "abc-123", "s", 12, 5, "example.demo")
        val idle = slot.copy(status = "done", humanTakeover = false)
        assertTrue(shown.accepts("alice@1", "abc-123", idle))
        assertFalse(shown.accepts("alice@2", "abc-123", idle))
        assertFalse(shown.accepts("alice@1", "other", idle))
        for (bad in listOf(slot, idle.copy(id = "other"), idle.copy(appPkg = "other.app"),
            idle.copy(previewEpoch = 6), idle.copy(displayId = 0), idle.copy(displayId = 13),
            idle.copy(taskActive = true), idle.copy(isSecureProtected = true), idle.copy(contentReady = false),
            idle.copy(waitingForConfirmation = true))) {
            assertFalse(shown.accepts("alice@1", "abc-123", bad))
        }
    }

    @Test fun delayedTapMayOnlyResumeAnExistingVerifiedMirrorWithoutChangingTheToolOutcome() {
        val result = ai.sol.next.bg.SkydiveVirtualCore.ToolResult(
            false, "no_ui_change", sourceSlot = "s", sourceDisplay = 12, sourceEpoch = 5,
            sourcePackage = "example.demo", delayedTap = true)
        assertTrue(result.canFollowScreen(resuming = true))
        assertFalse(result.ok)
        val pending = result.copy(text = "no_ui_change | EXPECT_FAILED: changed=false (expected true)")
        assertTrue(pending.canFollowScreen(resuming = true))
        assertFalse(pending.canFollowScreen(resuming = false))
        assertFalse(pending.ok)
        assertFalse(pending.copy(delayedTap = false).canFollowScreen(resuming = true))
        assertFalse(result.canFollowScreen(resuming = false))
        assertFalse(result.copy(delayedTap = false).canFollowScreen(true))
        assertFalse(result.copy(sourceSlot = null).canFollowScreen(true))
        assertFalse(result.copy(sourceDisplay = null).canFollowScreen(true))
        assertFalse(result.copy(sourceEpoch = null).canFollowScreen(true))
        assertFalse(result.copy(sourcePackage = "").canFollowScreen(true))
        assertTrue(result.copy(delayedTap = false, ok = true).canFollowScreen(false))
    }

    @Test fun automaticStartRequiresAnInitialReadNeverAnActionOrProbe() {
        fun opens(raw: String, images: Boolean = true) =
            MobileComputerUseShare.initialRead(Json.parseToJsonElement(raw).jsonObject, images)
        assertTrue(opens("""{"op":"observe","include_image":false}""", false))
        val shot = """{"op":"computer","actions":[{"type":"screenshot"}]}"""
        assertTrue(opens(shot))
        assertFalse(opens(shot, false))
        assertFalse(opens(shot.replace("screenshot", "click")))
        assertFalse(opens("""{"op":"observe","screen":"other"}"""))
        assertFalse(opens("""{"op":"observe","include_image":true}""", false))
        for (op in listOf("status", "watch", "stop", "js", "act")) {
            assertFalse(opens("""{"op":"$op"}"""))
        }
    }

    @Test fun idleShareOutlivesTenMinutesButRevokesOnSilentDisconnect() = runTest {
        var connected = true
        val guard = async { MobileComputerUseShare.awaitRevocation(MutableStateFlow(true)) { connected } }
        advanceTimeBy(3_600_000L)
        assertTrue(guard.isActive)
        connected = false
        advanceTimeBy(1_001L)
        assertTrue(guard.isCompleted)
        guard.await()
    }

    @Test fun foregroundLossDoesNotWaitForIdleCheck() = runTest {
        val foreground = MutableStateFlow(true)
        val guard = async { MobileComputerUseShare.awaitRevocation(foreground) { true } }
        runCurrent()
        foreground.value = false
        runCurrent()
        assertTrue(guard.isCompleted)
        guard.await()
    }

    @Test fun onlyExplicitContinuousModeOutlivesDefaultReactionBudget() = runTest {
        val ordinary = async { MobileComputerUseShare.runReactions(false) { awaitCancellation() } }
        val continuous = async { MobileComputerUseShare.runReactions(true) { awaitCancellation() } }
        advanceTimeBy(119_999L)
        assertTrue(ordinary.isActive)
        advanceTimeBy(2L)
        assertTrue(ordinary.isCompleted)
        assertNull(ordinary.await())
        advanceTimeBy(86_400_000L)
        assertTrue(continuous.isActive)
        continuous.cancel()
        continuous.join()
        assertTrue(continuous.isCancelled)
    }

    @Test fun onlyNamedChatFromPhonePortCanAuthorizeItsOwnThread() {
        assertEquals("abc-123", mobileShareThread("/thread/abc-123"))
        assertEquals("a_b", mobileShareThread("/thread/a_b"))
        for (path in listOf("", "/", "/thread/", "thread/abc", "/thread/abc?foo", "/thread/abc/def",
                "/thread/ abc", "/thread/a%20b", "/thread/" + "a".repeat(129))) {
            assertNull(path, mobileShareThread(path))
        }
        val active = session()
        assertTrue(active.belongsTo("alice@1", mobileShareThread("/thread/abc-123")))
        assertFalse(active.belongsTo("bob@1", "abc-123"))
        assertFalse(active.belongsTo("alice@2", "abc-123"))
        for (thread in listOf(null, "", "abc-123 ", "abc-124")) {
            assertFalse(active.belongsTo("alice@1", thread))
        }
    }

    @Test fun progressTicksKeepLeaseButDisplayControlAndPrivacyChangesRevokeIt() {
        val active = session()
        assertTrue(active.retainsSlot(slot.copy(frameVersion = 200, logVersion = 300, lastStep = "changed")))
        for (changed in listOf(null, slot.copy(id = "other"), slot.copy(displayId = 13),
                slot.copy(previewEpoch = 6), slot.copy(controlEpoch = 3), slot.copy(appPkg = "other"),
                slot.copy(backendMode = "worker_screen"), slot.copy(humanTakeover = false),
                slot.copy(status = "idle"), slot.copy(task = "replacement"), slot.copy(taskActive = true),
                slot.copy(waitingForConfirmation = true), slot.copy(isSecureProtected = true),
                slot.copy(contentReady = false), slot.copy(frameHeight = 641), slot.copy(frameWidth = 361),
                slot.copy(inputHeight = 641), slot.copy(inputWidth = 361))) {
            assertFalse(changed.toString(), active.retainsSlot(changed))
        }
    }

    @Test fun restartedShareDoesNotInheritOldCallLockEvenOnSameClockTick() {
        val previous = session()
        val replacement = session()
        assertNotEquals(previous, replacement)
        assertTrue(previous.callMutex.tryLock())
        assertFalse(previous.callMutex.tryLock())
        assertTrue(replacement.callMutex.tryLock())
        previous.callMutex.unlock()
        assertFalse(replacement.callMutex.tryLock())
        replacement.callMutex.unlock()
    }

    @Test fun aHeldActionAllowsLiveReadAndReportButNoSecondController() = runTest {
        val thread = "01a28704-ab00-766b-b774-0d3f6d1b9076"
        val grant = MobileComputerUseShare.State("alice@1", thread, slot, liveReactions = true) { true }
        val signals = mutableListOf<String>()
        val pipe = CliScreenPush(thread, this, { signals.add(it) }, { 100L }, {})
        grant.push = pipe
        assertTrue(grant.callMutex.tryLock())
        try {
            assertTrue(pipe.arm("turn", "Report changes", false))
            val labels = grant.readFrame({ true }) { listOf("updated") }!!
            val change = CliScreenPush.Change(1, labels, null, 100L)
            assertTrue(grant.publishChange(labels, change) { true })
            assertFalse(grant.callMutex.tryLock())
            val signal = Json.parseToJsonElement(signals.single()).jsonObject
            assertEquals(setOf("signal", "threadId"), signal.keys)
            assertEquals(change, pipe.claim(signal.getValue("signal").jsonPrimitive.content)?.change)
            val request = buildJsonObject { put("input", "what changed?") }
            assertTrue(grant.trail.attach(request).getValue("input").jsonPrimitive.content.contains("updated"))
            assertFalse(grant.publishChange(labels, change.copy(seq = 2)) { false })
            assertEquals(1, grant.trail.lastSequence)
        } finally {
            pipe.close()
            grant.callMutex.unlock()
        }
    }

    @Test fun aRevokedFrameCannotEscapeOrDelayTheNextSession() = runTest {
        var connected = true
        val grant = MobileComputerUseShare.State("alice@1", "abc-123", slot) { connected }
        val releaseFrame = kotlinx.coroutines.CompletableDeferred<Unit>()
        val held = async { grant.readFrame({ true }) { releaseFrame.await(); "obsolete" } }
        runCurrent()
        var secondRead = false
        val queued = async { grant.readFrame({ true }) { secondRead = true; "other" } }
        runCurrent()
        assertFalse(secondRead)
        connected = false
        assertEquals("new", session().readFrame({ true }) { "new" })
        releaseFrame.complete(Unit)
        assertNull(held.await())
        assertNull(queued.await())
        assertFalse(secondRead)
    }

    @Test fun screenshotOnlyToolDoesNotAdvertiseAccessibilityHandles() {
        val computer = MobileComputerUseShare.computerFunctionSchema()
        val properties = computer.getValue("actions").jsonObject.getValue("items").jsonObject
            .getValue("properties").jsonObject
        val types = properties.getValue("type").jsonObject.getValue("enum").jsonArray
        assertTrue(JsonPrimitive("screenshot") in types)
        assertTrue(JsonPrimitive("click") in types)
        assertTrue(JsonPrimitive("gesture") in types)
        val duration = properties.getValue("duration_ms").jsonObject
        assertEquals(JsonPrimitive(100), duration["minimum"])
        assertEquals(JsonPrimitive(1200), duration["maximum"])
        val tracks = properties.getValue("tracks").jsonObject
        assertEquals(JsonPrimitive(5), tracks["maxItems"])
        val path = tracks.getValue("items").jsonObject
        assertEquals(JsonPrimitive(64), path["maxItems"])
        val point = path.getValue("items").jsonObject
        assertTrue(JsonPrimitive("ms") in point.getValue("required").jsonArray)
        assertEquals(JsonPrimitive(1200), point.getValue("properties").jsonObject.getValue("ms").jsonObject["maximum"])
        assertFalse(JsonPrimitive("click_node") in types)
        assertFalse(JsonPrimitive("long_click_node") in types)
        assertFalse("node_id" in properties)
        val shared = MobileComputerUseShare.schema(includeImage = false)
        assertEquals(tracks, shared["tracks"])
        assertEquals(duration, shared["duration_ms"])
        assertTrue("node_id" in shared)
        assertTrue(JsonPrimitive("click_node") in shared.getValue("type").jsonObject.getValue("enum").jsonArray)
    }
}
