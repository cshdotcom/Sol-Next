/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.os

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TouchAdaptationPolicyTest {
    @Test
    fun legacyBooleanWithoutBuildVersionRequiresAdaptationAfterUpgrade() {
        assertTrue(TouchAdaptationPolicy.needsCheckForBuild(checkedBuild = 0, currentBuild = 1040))
    }

    @Test
    fun everyVersionCodeUpgradeTriggersAdaptationAgain() {
        assertTrue(TouchAdaptationPolicy.needsCheckForBuild(checkedBuild = 1039, currentBuild = 1040))
        assertTrue(TouchAdaptationPolicy.needsCheckForBuild(checkedBuild = 1040, currentBuild = 1041))
        assertFalse(TouchAdaptationPolicy.needsCheckForBuild(checkedBuild = 1040, currentBuild = 1040))
    }

    @Test
    fun pairedCheckAcceptsRealRmsWinWithSubpixelJitterAndResetsStaleProfile() {
        val apply = TouchAdaptationPolicy.evaluateTapCheck(
            proposalAccepted = true,
            hasExistingProfile = false,
            baselineErrors = listOf(8.0, 7.5, 9.0, 8.2, 7.8, 8.5, 8.1, 7.9),
            candidateErrors = listOf(1.2, 1.4, 1.1, 1.3, 1.5, 1.2, 1.1, 1.4),
            density = 3f,
        )
        assertEquals(TouchAdaptationPolicy.CalibrationAction.APPLY_CANDIDATE, apply.action)

        val reset = TouchAdaptationPolicy.evaluateTapCheck(
            proposalAccepted = false,
            hasExistingProfile = true,
            baselineErrors = listOf(6.0, 6.2, 5.8, 6.1),
            candidateErrors = listOf(0.8, 0.9, 1.0, 0.7),
            density = 3f,
        )
        assertEquals(TouchAdaptationPolicy.CalibrationAction.RESET_STALE_PROFILE, reset.action)
    }

    @Test
    fun scaledPreviewNeverShrinksAuthoritativeInputResolution() {
        assertEquals(
            1080 to 2400,
            TouchAdaptationPolicy.resolveSnapshotInputSize(
                snapWidth = 1080,
                snapHeight = 2400,
                authoritativeWidth = 1080,
                authoritativeHeight = 2400,
                bitmapWidth = 540,
                bitmapHeight = 1200,
            ),
        )
    }
}
