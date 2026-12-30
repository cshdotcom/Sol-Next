// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VirtualLaunchIsolationTest {
    private val home = VirtualLaunchIsolation.Home(8, 10, VirtualLaunchIsolation.HOME, 27)
    private val pkg = VirtualLaunchIsolation.HOME_PACKAGE

    @Test fun homeExceptionRequiresExactComponentAndOwnedNonMainDisplay() {
        assertFalse(VirtualLaunchIsolation.allows(pkg, pkg, true))
        assertTrue(home.permits(pkg, pkg))
        assertFalse(home.permits("other", pkg))
        assertFalse(home.permits(pkg, null))
        for (bad in listOf(home.copy(display = 0), home.copy(user = -1), home.copy(mainTask = -1),
                home.copy(component = null), home.copy(component = "ai.sol.next/.canvas.SolCanvasActivity"),
                home.copy(component = "other/.skydive.SolSkydiveHomeActivity"))) {
            val unexpected = { error("Refused before submission") }
            assertFalse(VirtualLaunchIsolation.launch(pkg, pkg, true, { true }, true,
                unexpected, unexpected, unexpected, bad))
        }
    }

    @Test fun homeVerifiesActualComponentUserAndTaskAndNeverReplays() {
        val component = VirtualLaunchIsolation.HOME
        assertTrue(home.matches(8, 10, component, 32))
        assertFalse(home.matches(8, 10, component, 27))
        assertFalse(home.matches(8, 10, "ai.sol.next/.canvas.SolCanvasActivity", 32))
        assertFalse(home.matches(8, 10, null, 32))
        assertFalse(home.matches(8, 0, component, 32))
        assertFalse(home.matches(0, 10, component, 32))
        assertFalse(home.matches(7, 10, component, 32))
        for (binder in listOf(false, true)) for (owned in listOf(false, true)) {
            var calls = 0
            assertFalse(VirtualLaunchIsolation.launch(pkg, pkg, true, { owned }, binder,
                { calls++; true }, { calls++; true }, { false }, home))
            assertEquals(if (owned) 1 else 0, calls)
        }
    }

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
