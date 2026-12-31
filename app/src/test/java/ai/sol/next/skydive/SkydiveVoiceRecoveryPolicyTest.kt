/*
 * Copyright (c) 2026 codex go (codex go) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.skydive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runTest

class SkydiveVoiceRecoveryPolicyTest {
    @Test fun captureTimePlaybackSurvivesSlowAsrAndChangingNarration() {
        val overlap = SkydiveVoiceRecoveryPolicy.Overlap(7)
        overlap.observe("现在我来检查文件，打开目录。")
        overlap.observe("现在我来检查文件，打开目录。查看最后一行。")
        overlap.observe("")
        assertTrue(overlap.echo("打开目录", "打开木录", ""))
        assertTrue(overlap.echo("查看最后一行", "查看最后一行", "下一份文档"))
        assertTrue(overlap.echo("无关原文", "检查文件", ""))
        assertTrue(overlap.echo("下一份文档", "下一份文档", "下一份文档"))
        assertFalse(overlap.echo("别动", "别动", ""))
        assertFalse(overlap.echo("换成英文", "换成英文", "下一份文档"))
        assertFalse(SkydiveVoiceRecoveryPolicy.Overlap(7).echo("打开目录", "打开目录", ""))
    }

    @Test fun awaitingEchoVerificationDoesNotCancelOrReleaseAnotherUtterance() {
        val checks = SkydiveVoiceRecoveryPolicy.SpeakerChecks()
        val first = SkydiveVoiceRecoveryPolicy.Overlap(4)
        val second = SkydiveVoiceRecoveryPolicy.Overlap(4)
        checks.hold(first)
        checks.hold(first) // multiple system partials
        checks.hold(second)
        checks.release(first)
        checks.release(first)
        assertTrue(checks.waiting(4))
        assertFalse(checks.waiting(5))
        checks.release(second)
        assertFalse(checks.waiting(4))
    }

    @Test fun actionsWakeOnlyWhenAllPendingSpeechHasCleared() = runTest {
        val checks = SkydiveVoiceRecoveryPolicy.SpeakerChecks()
        val a = SkydiveVoiceRecoveryPolicy.Overlap(8)
        val b = SkydiveVoiceRecoveryPolicy.Overlap(8)
        checks.hold(a)
        checks.hold(b)
        val ready = async(start = CoroutineStart.UNDISPATCHED) { checks.awaitQuiet(8) { true } }
        checks.release(a)
        testScheduler.runCurrent()
        assertFalse(ready.isCompleted)
        checks.release(b)
        assertTrue(ready.await())
        assertEquals(0L, testScheduler.currentTime)
        checks.hold(a)
        var valid = true
        val stale = async(start = CoroutineStart.UNDISPATCHED) { checks.awaitQuiet(8) { valid } }
        valid = false
        checks.invalidate()
        assertFalse(stale.await())
        checks.hold(b)
        val cancelled = async(start = CoroutineStart.UNDISPATCHED) { checks.awaitQuiet(8) { true } }
        cancelled.cancelAndJoin()
        assertTrue(cancelled.isCancelled)
        assertFalse(checks.awaitQuiet(8) { true })
        assertEquals(40_000L, testScheduler.currentTime)
    }

    @Test fun transientZeroReadsRetryBeforeRecorderIsReopened() {
        assertEquals(
            SkydiveVoiceRecoveryPolicy.RecorderReadAction.RETRY,
            SkydiveVoiceRecoveryPolicy.recorderReadAction(0, 1),
        )
        assertEquals(
            SkydiveVoiceRecoveryPolicy.RecorderReadAction.RETRY,
            SkydiveVoiceRecoveryPolicy.recorderReadAction(0, 2),
        )
        assertEquals(
            SkydiveVoiceRecoveryPolicy.RecorderReadAction.REOPEN,
            SkydiveVoiceRecoveryPolicy.recorderReadAction(0, SkydiveVoiceRecoveryPolicy.ZERO_READ_RETRY_LIMIT),
        )
        assertEquals(
            SkydiveVoiceRecoveryPolicy.RecorderReadAction.REOPEN,
            SkydiveVoiceRecoveryPolicy.recorderReadAction(-6, 0),
        )
        assertEquals(
            SkydiveVoiceRecoveryPolicy.RecorderReadAction.ACCEPT,
            SkydiveVoiceRecoveryPolicy.recorderReadAction(640, 0),
        )
    }

    @Test fun recorderRecoveryBackoffIsExponentialAndBounded() {
        assertEquals(150L, SkydiveVoiceRecoveryPolicy.recorderRetryDelayMs(1))
        assertEquals(300L, SkydiveVoiceRecoveryPolicy.recorderRetryDelayMs(2))
        assertEquals(600L, SkydiveVoiceRecoveryPolicy.recorderRetryDelayMs(3))
        assertEquals(1_200L, SkydiveVoiceRecoveryPolicy.recorderRetryDelayMs(4))
        assertEquals(2_400L, SkydiveVoiceRecoveryPolicy.recorderRetryDelayMs(9))
    }

    @Test fun ttsWatchdogHasMinimumAndMaximumBounds() {
        assertEquals(2_800L, SkydiveVoiceRecoveryPolicy.ttsWatchdogDelayMs(1))
        assertEquals(15_800L, SkydiveVoiceRecoveryPolicy.ttsWatchdogDelayMs(55))
        assertEquals(90_000L, SkydiveVoiceRecoveryPolicy.ttsWatchdogDelayMs(500))
    }

    @Test fun bargeInAcceptsLoudPeaksOrSustainedModerateSpeechEnergy() {
        assertTrue(SkydiveVoiceRecoveryPolicy.shouldBargeIn(5_200, 100.0))
        assertTrue(SkydiveVoiceRecoveryPolicy.shouldBargeIn(2_600, 1_200.0))
        assertFalse(SkydiveVoiceRecoveryPolicy.shouldBargeIn(2_599, 2_000.0))
        assertFalse(SkydiveVoiceRecoveryPolicy.shouldBargeIn(3_000, 1_199.0))
    }
}
