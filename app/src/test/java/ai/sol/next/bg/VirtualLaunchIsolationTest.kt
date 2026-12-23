// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VirtualLaunchIsolationTest {
    @Test fun refusesMainForegroundOrUnknownPackageBeforeDispatch() {
        val unexpected = { error("Unexpected launch or verification") }
        for ((target, main) in listOf(
            "app" to "APP", "app" to null, "app" to " ", null to "home", "" to "home",
        )) {
            assertFalse(VirtualLaunchIsolation.launch(
                target, main, true, { true }, true, unexpected, unexpected, unexpected,
            ))
        }
        assertTrue(VirtualLaunchIsolation.allows(null, "home", isolated = false))
    }

    @Test fun submissionAndVerificationFailuresNeverSwitchTransports() {
        for (useBinder in listOf(true, false)) {
            for (submitted in listOf(true, false)) {
                val calls = mutableListOf<String>()
                assertFalse(VirtualLaunchIsolation.launch(
                    "app", "home", true, { true }, useBinder,
                    binder = { calls += "binder"; submitted },
                    command = { calls += "command"; submitted },
                    verify = { calls += "verify"; false },
                ))
                val expected = mutableListOf(if (useBinder) "binder" else "command")
                if (submitted) expected += "verify"
                assertEquals(expected, calls)
            }
        }
    }

    @Test fun requiresContinuousOwnershipUntilVerificationCompletes() {
        for (loss in listOf("before", "dispatch", "verify", "never")) {
            var owned = loss != "before"
            val calls = mutableListOf<String>()
            val ok = VirtualLaunchIsolation.launch(
                "app", "home", true, { owned }, true,
                binder = { calls += "binder"; owned = loss != "dispatch"; true },
                command = { error("Unexpected retry") },
                verify = { calls += "verify"; owned = loss != "verify"; true },
            )
            assertEquals(loss == "never", ok)
            assertEquals(loss != "before", "binder" in calls)
            assertEquals(loss == "verify" || loss == "never", "verify" in calls)
        }
    }

    @Test fun onlyExactDisplayProfileAndForegroundPackageCanConfirmLaunch() {
        fun matches(display: Int, user: Int, pkg: String?) =
            VirtualLaunchIsolation.matchesTop(8, 10, "app", display, user, pkg)
        assertTrue(matches(8, 10, "app"))
        assertFalse(matches(0, 10, "app"))
        assertFalse(matches(7, 10, "app"))
        assertFalse(matches(8, 0, "app"))
        assertFalse(matches(8, 10, "previous"))
        assertFalse(matches(8, 10, null))
        assertFalse(VirtualLaunchIsolation.matchesTop(0, 10, "app", 0, 10, "app"))
        assertFalse(VirtualLaunchIsolation.matchesTop(8, -1, "app", 8, -1, "app"))
    }
}
