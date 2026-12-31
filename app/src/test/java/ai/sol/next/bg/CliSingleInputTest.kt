// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.core.agent.FocusedInputSnapshot
import ai.sol.next.core.agent.UiBounds
import ai.sol.next.core.agent.UiElement
import ai.sol.next.os.GroundedClickSafety
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class CliSingleInputTest {
    @Test fun landscapeTapRoundTripsEvenAtNativeResolution() {
        for (extent in listOf(1080, 2400, 3840)) {
            for (px in 0 until extent) {
                assertEquals(px, CliSingleInput.pixel(px.toFloat() / (extent - 1), extent))
            }
        }
        for (bad in listOf(Float.NaN, Float.POSITIVE_INFINITY, -0.001f, 1.01f)) {
            assertNull(CliSingleInput.pixel(bad, 2400))
        }
        assertNull(CliSingleInput.pixel(0f, 1))
    }

    private val list = UiElement(7, "list", "", bounds = UiBounds(70, 150, 800, 840), scrollable = true)

    @Test fun strictTapUsesOnlyAConfirmedProtocolBeforeDispatch() {
        val old = intArrayOf(2000, 42, 1072)
        assertFalse(CliSingleInput.supportsTap(null, 1072) { error("unknown binder") })
        assertFalse(CliSingleInput.supportsTap(old, 1073) { error("wrong version") })
        assertFalse(CliSingleInput.supportsTap(old + -1, 1072) { error("invalid flags") })
        assertTrue(CliSingleInput.supportsTap(old + 7, 1072) { error("already advertised") })
        for (identity in listOf(old, old + 3)) for (supported in listOf(true, false)) {
            var probes = 0
            assertEquals(supported, CliSingleInput.supportsTap(identity, 1072) { probes++; supported })
            assertEquals(1, probes)
        }
    }

    @Test fun singleCoordinateTapSendsOneDownOneUpOrCancelsWithoutReplay() {
        val packet = requireNotNull(CliSingleInput.tapPacket(3, 101, 201, 100, 200))
        val plan = requireNotNull(SolTouchTimeline.decode(packet))
        assertEquals(3, plan.rotation)
        assertTrue(plan.paths.single().points.all { it.x == 100f && it.y == 200f })
        val down = SolTouchTimeline.Kind.DOWN
        val move = SolTouchTimeline.Kind.MOVE
        val up = SolTouchTimeline.Kind.UP
        val cancel = SolTouchTimeline.Kind.CANCEL
        for ((lost, expected) in listOf(null to listOf(down, move, up), down to listOf(down, cancel),
            move to listOf(down, move, cancel), up to listOf(down, move, up, cancel))) {
            val events = mutableListOf<SolTouchTimeline.Kind>()
            var now = 0L
            val result = SolTouchTimeline.play(plan, { now }, { now += it }, { true }) {
                events += it.kind
                it.kind != lost
            }
            assertEquals(lost == null, result)
            assertEquals(expected, events)
            if (result) assertEquals(28L, now)
        }
    }

    @Test fun staleRotationInvalidCoordinatesAndLostDisplayNeverRetarget() {
        assertNull(CliSingleInput.tapPacket(-1, 30, 60, 1, 1))
        assertNull(CliSingleInput.tapPacket(0, 30, 60, -1, 1))
        assertNull(CliSingleInput.tapPacket(0, 30, 60, 30, 1))
        assertNull(CliSingleInput.tapPacket(0, 30, 60, 1, 60))
        val plan = requireNotNull(SolTouchTimeline.decode(requireNotNull(CliSingleInput.tapPacket(0, 30, 60, 1, 1))))
        val events = mutableListOf<SolTouchTimeline.Kind>()
        var owns = true
        assertFalse(SolTouchTimeline.play(plan, { 0L }, { owns = false }, { owns }) {
            events += it.kind
            true
        })
        assertEquals(listOf(SolTouchTimeline.Kind.DOWN, SolTouchTimeline.Kind.CANCEL), events)
    }

    @Test fun freshTreeHandoffRequiresCurrentBuildAndCurrentProtocol() {
        val legacy = intArrayOf(2000, 42, 1122)
        val required = CliSingleInput.FRESH_UI_TREE
        val features = CliSingleInput.HELPER_FEATURES
        assertEquals(7, features and 7) // preserve the legacy input bits
        for (ids in listOf(null, legacy, legacy + 7, legacy + -1, intArrayOf(2000, 42, 1121, features))) {
            assertFalse(CliSingleInput.supports(ids, 1122, required))
        }
        assertTrue(CliSingleInput.supports(legacy + features, 1122, required))
        assertTrue(CliSingleInput.supports(legacy + (features or 16), 1122, required))
    }

    @Test fun sameVersionAloneNeverAuthorizesAProfileWriteOrStrictBack() {
        val old = intArrayOf(2000, 42, 1072)
        for (reply in listOf(null, old, old + 0, old + -1, intArrayOf(2000, 42, 1071, 3))) {
            assertFalse(CliSingleInput.supports(reply, 1072, CliSingleInput.FOCUSED_TEXT))
            assertFalse(CliSingleInput.supports(reply, 1072, CliSingleInput.BACK_ONCE))
        }
        assertTrue(CliSingleInput.supports(old + 1, 1072, CliSingleInput.FOCUSED_TEXT))
        assertFalse(CliSingleInput.supports(old + 1, 1072, CliSingleInput.BACK_ONCE))
        assertFalse(CliSingleInput.supports(old + 2, 1072, CliSingleInput.FOCUSED_TEXT))
        assertTrue(CliSingleInput.supports(old + 3, 1072, CliSingleInput.BACK_ONCE))
    }

    @Test fun backNeverRetriesADownOrUpEvenOnLostReply() {
        for (down in listOf(false, true)) for (up in listOf(false, true)) {
            val events = mutableListOf<String>()
            val result = CliSingleInput.backPair({ events += "down"; down }) { cancelled ->
                events += if (cancelled) "cancel" else "up"
                up
            }
            assertEquals(down && up, result)
            assertEquals(listOf("down", if (down) "up" else "cancel"), events)
        }
    }

    @Test fun legacyBackOnlyAcceptsOneExplicitTopLeftControl() {
        val back = UiElement(3, "button", "返回", bounds = UiBounds(10, 22, 140, 84), clickable = true)
        assertSame(back, CliSingleInput.backTarget(listOf(list, back)))
        assertNull(CliSingleInput.backTarget(listOf(back, back.copy(id = 4, label = "Navigate up"))))
        for (wrong in listOf(back.copy(label = ""), back.copy(label = "Feedback"), back.copy(label = "返回并提交"),
            back.copy(enabled = false), back.copy(fromOcr = true), back.copy(checkable = true),
            back.copy(editable = true), back.copy(bounds = UiBounds(10, 800, 120, 910))))
            assertNull(CliSingleInput.backTarget(listOf(wrong)))
    }

    @Test fun acceptedFalseAndLostReceiptsNeverRetry() {
        for (reply in listOf(true, false, null)) {
            var sends = 0
            val scope = CliDisplayScope(7, "app", false, authorizeClick = { true })
            val result = CliSingleInput.send(scope::claimClick) {
                sends++
                reply ?: error("reply lost")
            }.orDrag { error("replayed") }
            assertEquals(if (reply == true) CliSingleInput.ACCEPTED else CliSingleInput.UNCERTAIN, result)
            assertEquals(1, sends)
            assertFalse(scope.claimClick())
        }
    }

    @Test fun unsupportedMayDragOnceButRefusalIsTerminal() {
        var drags = 0
        for (enabled in listOf(false, true)) {
            val scope = CliDisplayScope(7, "app", false, authorizeClick = { enabled })
            val result = CliSingleInput.UNSUPPORTED.orDrag {
                CliSingleInput.send(scope::claimClick) { drags++; true }
            }.orDrag { error("replayed") }
            assertEquals(if (enabled) CliSingleInput.ACCEPTED else CliSingleInput.BLOCKED, result)
            assertFalse(scope.claimClick())
        }
        assertEquals(1, drags)
    }

    @Test fun cancellationPropagatesWithoutRearming() {
        val scope = CliDisplayScope(7, "app", false, authorizeClick = { true })
        assertThrows(CancellationException::class.java) {
            CliSingleInput.send(scope::claimClick) { throw CancellationException() }.orDrag { error("replayed") }
        }
        assertFalse(scope.claimClick())
    }

    @Test fun numberedScrollNeverChoosesANeighbourOrWrongAxis() {
        val pager = list.copy(id = 8, className = "ViewPager", bounds = UiBounds(0, 0, 999, 999))
        val rows = listOf(list, pager, list.copy(id = 9, enabled = false), list.copy(id = 10, fromOcr = true))
        assertEquals(list, CliSingleInput.scrollTarget(rows, null, "down"))
        assertEquals(pager, CliSingleInput.scrollTarget(rows, 8, "right"))
        for (id in 8..11) assertNull(CliSingleInput.scrollTarget(rows, id, "up"))
        assertNull(CliSingleInput.scrollTarget(rows, 7, "unknown"))
    }

    @Test fun clippedDragMustStayAboveKeyboardAndInsideRequestedBounds() {
        for (direction in listOf("up", "down", "left", "right")) {
            val path = GroundedClickSafety.computeScrollDragSegment(direction, intArrayOf(70,150,800,840), true, 600)
            assertTrue(CliSingleInput.withinTarget(path, list, 600))
            assertFalse(CliSingleInput.withinTarget(path, list, 100))
            assertFalse(CliSingleInput.withinTarget(path, list.copy(bounds = UiBounds(0,0,40,40)), 600))
        }
    }

    @Test fun focusCannotBeInferredFromASingleEditor() {
        val field = list.copy(editable = true, focused = true)
        val focus = FocusedInputSnapshot(elementId = 7)
        assertTrue(CliSingleInput.focused(field, focus))
        for (wrong in listOf(field.copy(focused = false), field.copy(enabled = false),
            field.copy(editable = false), field.copy(fromOcr = true), field.copy(id = 8)))
            assertFalse(CliSingleInput.focused(wrong, focus))
        assertFalse(CliSingleInput.focused(field, focus.copy(isPassword = true)))
        assertFalse(CliSingleInput.focused(field, null))
    }

    @Test fun profileWriteRequiresTheSameWindowFieldAndValue() {
        fun key(display: Int = 7, pkg: String = "app", window: Int = 2, bounds: String = "10 20 30 40",
            type: String = "EditText", resource: String = "search", text: String = "previous value") =
            CliSingleInput.editorKey(display, pkg, window, bounds, type, resource, text)
        assertNull(key(display = 0))
        assertNull(key(window = -1))
        assertNull(key(pkg = ""))
        val expected = requireNotNull(key())
        assertFalse(expected.contains("previous value"))
        for (changed in listOf(key(8), key(pkg = "other"), key(window = 4), key(bounds = "10 20 30 41"),
            key(type = "Other"), key(resource = "phone"), key(text = "new value")))
            assertNotEquals(expected, changed)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun delayedOrEarlyFrameOnlyChangesWaitNeverDispatchCount() = runTest {
        val action = LiveScreenObservation(10, 2, 101)
        for ((hash, expected) in listOf(202L to 28L, 101L to 130L, 0L to 130L)) {
            var sends = 0
            val start = testScheduler.currentTime
            val frame = MutableStateFlow(2L)
            CliSingleInput.send({ true }) { sends++; frame.value = 3; true }.orDrag { error("replayed") }
            action.awaitRead(frame, 28L, sample = { action.changed(true, frame.value, hash) }) { delay(130L) }
            assertEquals(expected, testScheduler.currentTime - start)
            assertEquals(1, sends)
            assertEquals(0, frame.subscriptionCount.value)
        }
    }
}
