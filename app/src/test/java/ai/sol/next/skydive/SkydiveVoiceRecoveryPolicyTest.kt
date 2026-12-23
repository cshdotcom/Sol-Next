/*
 * Copyright (c) 2026 codex go (codex go) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.skydive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SkydiveVoiceRecoveryPolicyTest {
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
