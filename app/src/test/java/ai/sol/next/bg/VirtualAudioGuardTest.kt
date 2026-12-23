// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.bg.VirtualAudioGuard.*
import ai.sol.next.bg.VirtualAudioGuard.Target
import org.junit.Assert.*
import org.junit.Test

class VirtualAudioGuardTest {
    private val video = Target("com.example.video", 10_201)
    private val other = Target("com.example.other", 10_202)
    private val active = Candidate(video, false)
    private val ops = Fake()
    private val guard = VirtualAudioGuard(ops)

    private class Fake : Operations {
        val settings = mutableMapOf<Pair<Target, Op>, String?>()
        val writes = mutableListOf<Triple<Target, Op, String>>()
        var fail: Pair<Op, String>? = null
        var noEffect = false
        var stillSafe = true
        override fun read(target: Target, op: Op): String? = settings.getOrDefault(target to op, "allow")
        override fun write(target: Target, op: Op, mode: String): Boolean {
            writes += Triple(target, op, mode)
            if (fail == (op to mode)) return false
            if (!noEffect) settings[target to op] = mode
            return true
        }
        override fun safe(display: Int, target: Target) = stillSafe
    }

    private fun apply(
        id: Int = 7, candidate: Candidate = active, action: Action = Action.SYNC, now: Long = 10L,
    ): Reply {
        val plan = guard.sync(id, candidate, action, now)
        if (plan.state != State.READY) return plan
        return guard.sync(id, candidate, action, now, Lease.parse(requireNotNull(plan.lease).record))
    }

    @Test fun protectsPhoneSharedUidCallsAndUnknownIdentity() {
        fun eligible(
            pkg: Target = video, phone: Set<String>? = setOf("com.example.player"),
            uidPackages: List<String>? = listOf(pkg.pkg), normal: Boolean = true, protected: Boolean = false,
        ) = VirtualAudioGuard.eligible(pkg, 10_000, phone, uidPackages, normal, protected)
        assertTrue(eligible())
        assertFalse(eligible(phone = setOf("home", video.pkg)))
        assertFalse(eligible(phone = null))
        assertFalse(eligible(phone = emptySet()))
        assertFalse(eligible(uidPackages = null))
        assertFalse(eligible(uidPackages = listOf(video.pkg, "shared.player")))
        assertFalse(eligible(pkg = Target("ai.sol.next", 10_000)))
        assertFalse(eligible(pkg = Target("com.example.system", 1000)))
        assertFalse(eligible(pkg = Target("com.example.work", 110_100)))
        assertFalse(eligible(normal = false))
        assertFalse(eligible(protected = true))
        assertFalse(eligible(pkg = Target("bad;command", 10_201)))
        assertEquals(State.PROTECTED, apply(id = 0).state)
        assertTrue(ops.writes.isEmpty())
    }

    @Test fun parserRefusesUnsupportedOrUidScopedPolicies() {
        fun parse(raw: String) = VirtualAudioGuard.parseMode(raw, Op.PLAY_AUDIO)
        assertEquals("allow", parse("No operations.\nDefault mode: allow\n"))
        assertEquals("allow", parse("PLAY_AUDIO: allow; time=+1m ago"))
        assertEquals("ignore", parse("PLAY_AUDIO: ignore"))
        assertNull(parse("No operations."))
        assertNull(parse("Uid mode: PLAY_AUDIO: ignore\nPLAY_AUDIO: allow"))
        assertNull(parse("PLAY_AUDIO: allow\nPLAY_AUDIO: ignore"))
        assertNull(parse("TAKE_AUDIO_FOCUS: allow"))
        assertNull(parse("Error: unknown package"))
        assertNull(Lease.parse("1000:android:1"))
        assertNull(Lease.parse("10102:pkg;who:1"))
    }

    @Test fun defaultQuietWaitsForDurableRecordAndRequiresMatchingOwner() {
        val first = guard.sync(7, active, Action.SYNC, 5)
        assertEquals(State.READY, first.state)
        assertTrue(ops.writes.isEmpty())
        assertEquals(State.PROTECTED, guard.sync(7, Candidate(other, false), Action.SYNC, 7, first.lease).state)
        ops.stillSafe = false
        assertEquals(State.PROTECTED, guard.sync(7, active, Action.SYNC, 8, first.lease).state)
        assertTrue(ops.writes.isEmpty())
        ops.stillSafe = true
        assertEquals(State.QUIET, apply().state)
        assertEquals("ignore", ops.read(video, Op.PLAY_AUDIO))
        assertEquals("ignore", ops.read(video, Op.TAKE_AUDIO_FOCUS))
        repeat(10) { assertEquals(State.QUIET, apply().state) }
        assertEquals(2, ops.writes.size)
    }

    @Test fun permissionsNeverGetBroaderThanOriginal() {
        for (mode in listOf("ignore", "default", "deny", "foreground", null)) {
            ops.settings[video to Op.PLAY_AUDIO] = mode
            assertEquals(State.PROTECTED, apply(action = Action.MUTE).state)
            guard.forget(7)
        }
        assertTrue(ops.writes.isEmpty())
        ops.settings[video to Op.PLAY_AUDIO] = "allow"
        ops.settings[video to Op.TAKE_AUDIO_FOCUS] = "ignore"
        assertEquals(State.QUIET, apply().state)
        guard.clear()
        assertEquals("ignore", ops.read(video, Op.TAKE_AUDIO_FOCUS))
        assertTrue(ops.writes.all { it.second == Op.PLAY_AUDIO })
    }

    @Test fun manualUnmutePersistsUntilAppChanges() {
        apply()
        assertEquals(State.AUDIBLE, apply(action = Action.PLAY).state)
        assertEquals(State.AUDIBLE, apply().state)
        assertEquals("allow", ops.read(video, Op.PLAY_AUDIO))
        assertEquals(State.QUIET, apply(candidate = Candidate(other, false)).state)
        assertEquals("ignore", ops.read(other, Op.PLAY_AUDIO))
        assertEquals(State.QUIET, apply().state)
        assertEquals("allow", ops.read(other, Op.PLAY_AUDIO))
        assertEquals(State.PROTECTED, guard.sync(7, null, Action.SYNC, 500).state)
        assertEquals("allow", ops.read(video, Op.PLAY_AUDIO))
    }

    @Test fun gameNeedsExplicitMuteAndManualRollbackStaysAudible() {
        val game = active.copy(game = true)
        assertEquals(State.PROTECTED, apply(candidate = game).state)
        assertTrue(ops.writes.isEmpty())
        assertEquals(State.QUIET, apply(candidate = game, action = Action.MUTE).state)
        assertEquals(State.QUIET, apply(candidate = game).state)
        assertEquals(State.AUDIBLE, apply(candidate = game, action = Action.PLAY).state)
        assertEquals("allow", ops.read(video, Op.PLAY_AUDIO))
    }

    @Test fun twoDisplaysReleaseOnceIncludingTransfer() {
        val lease = requireNotNull(apply(id = 7).lease)
        assertEquals(State.QUIET, apply(id = 8).state)
        guard.transfer(8, 9)
        assertTrue(guard.forget(8))
        assertEquals(State.SHARED, apply(id = 7, action = Action.PLAY).state)
        assertFalse(guard.recover(lease))
        assertEquals("ignore", ops.read(video, Op.PLAY_AUDIO))
        assertTrue(guard.forget(9))
        assertEquals("allow", ops.read(video, Op.PLAY_AUDIO))
        assertEquals(listOf(lease), guard.drainReleased())
        assertEquals(4, ops.writes.size)
    }

    @Test fun partialApplyUnwindsAndUnconfirmedWritesDoNotReportSuccess() {
        ops.fail = Op.PLAY_AUDIO to "ignore"
        assertEquals(State.FAILED, apply().state)
        assertEquals("allow", ops.read(video, Op.TAKE_AUDIO_FOCUS))
        assertEquals("allow", ops.read(video, Op.PLAY_AUDIO))
        ops.fail = null
        ops.noEffect = true
        assertEquals(State.FAILED, apply(action = Action.MUTE).state)
    }

    @Test fun failedRestoreIsRetainedAndRetried() {
        val lease = requireNotNull(apply().lease)
        ops.fail = Op.PLAY_AUDIO to "allow"
        assertFalse(guard.forget(7))
        assertTrue(guard.drainReleased().isEmpty())
        ops.fail = null
        guard.retryPending()
        assertEquals(listOf(lease), guard.drainReleased())
        assertEquals("allow", ops.read(video, Op.PLAY_AUDIO))
    }

    @Test fun recoveryRechecksModesAndRespectsExternalChanges() {
        val lease = requireNotNull(apply().lease)
        ops.settings[video to Op.PLAY_AUDIO] = "deny"
        val restarted = VirtualAudioGuard(ops)
        assertTrue(restarted.recover(requireNotNull(Lease.parse(lease.record))))
        assertEquals("deny", ops.read(video, Op.PLAY_AUDIO))
        assertEquals("allow", ops.read(video, Op.TAKE_AUDIO_FOCUS))
        assertTrue(ops.writes.none { it.second == Op.PLAY_AUDIO && it.third == "allow" })
    }

    @Test fun periodicCheckDoesNotReapplyOverUserChange() {
        apply()
        ops.settings[video to Op.PLAY_AUDIO] = "allow"
        assertEquals(State.FAILED, apply(now = 16_000L).state)
        assertEquals(State.AUDIBLE, apply(now = 17_000L).state)
        assertEquals(1, ops.writes.count { it.second == Op.PLAY_AUDIO })
    }

    @Test fun lostObserversReleaseOnlyExpiredDisplays() {
        assertFalse(guard.needsWatch())
        apply(id = 7, now = 1L)
        apply(id = 8, now = 2L)
        assertTrue(guard.needsWatch())
        apply(id = 8, now = 11_000L)
        guard.expire(now = 12_001L)
        assertEquals("ignore", ops.read(video, Op.PLAY_AUDIO))
        guard.expire(now = 23_000L)
        assertEquals("allow", ops.read(video, Op.PLAY_AUDIO))
        assertFalse(guard.needsWatch())
    }

    @Test fun userChoiceSurvivesTemporaryProtection() {
        apply()
        apply(action = Action.PLAY)
        guard.sync(7, null, Action.SYNC, 22L)
        assertEquals(State.AUDIBLE, apply(now = 25L).state)
        assertEquals("allow", ops.read(video, Op.PLAY_AUDIO))
    }

    @Test fun android15ForegroundFocusIsRestoredExactlyAfterCrash() {
        val foreground = VirtualAudioGuard.parseMode("No operations.\nDefault mode: foreground", Op.TAKE_AUDIO_FOCUS)
        assertEquals("foreground", foreground)
        ops.settings[video to Op.TAKE_AUDIO_FOCUS] = foreground
        val lease = requireNotNull(apply().lease)
        assertEquals("ignore", ops.read(video, Op.TAKE_AUDIO_FOCUS))
        val recovered = requireNotNull(Lease.parse(lease.record))
        assertEquals("foreground", recovered.focusMode)
        assertTrue(VirtualAudioGuard(ops).recover(recovered))
        assertEquals("foreground", ops.read(video, Op.TAKE_AUDIO_FOCUS))
        assertTrue(ops.writes.none { it.second == Op.TAKE_AUDIO_FOCUS && it.third == "allow" })
        assertEquals("allow", requireNotNull(Lease.parse("10201:com.example.video:1")).focusMode)
        assertNull(requireNotNull(Lease.parse("10201:com.example.video:0")).focusMode)
    }
}
