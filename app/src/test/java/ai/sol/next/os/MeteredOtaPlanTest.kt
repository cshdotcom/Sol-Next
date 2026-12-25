/* SPDX-License-Identifier: Apache-2.0 */
package ai.sol.next.os

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MeteredOtaPlanTest {
    private val large = MeteredOtaPlan("release", MeteredOtaPlan.CONFIRM_BYTES, patch = true)
    private val small = large.copy(bytes = large.bytes - 1)

    @Test fun meteredThresholdUsesPlannedPatchNotApk() {
        assertFalse(small.requiresChoice(false, false, null, null))
        assertTrue(large.requiresChoice(false, false, null, null))
        assertFalse(large.requiresChoice(true, false, null, null))
        assertFalse(large.requiresChoice(false, true, null, null))
    }

    @Test fun oneTimeApprovalIsBoundToReleaseKindAndMaximumTransferSize() {
        assertFalse(large.requiresChoice(false, false, large, null))
        assertTrue(large.requiresChoice(false, false, small, null))
        assertTrue(large.copy(patch = false).requiresChoice(false, false, large, null))
        assertTrue(large.copy(releaseSha = "next").requiresChoice(false, false, large, null))
    }

    @Test fun waitingAppliesToOneReleaseUntilUnmeteredOrExplicitOverride() {
        assertTrue(large.requiresChoice(false, true, null, "release"))
        assertTrue(small.requiresChoice(false, false, null, "release"))
        assertFalse(large.requiresChoice(false, true, null, "previous"))
        assertFalse(large.requiresChoice(true, false, null, "release"))
        assertFalse(large.requiresChoice(false, false, large, "release"))
    }
}
