// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.os

import ai.sol.next.core.agent.LocalScreenAgent
import ai.sol.next.core.graph.SolInstantIntentLauncher
import org.junit.Assert.*
import org.junit.Test

class DeviceExecutionTest {
    @Test fun onlyThePreflightedNameInThisSequenceSkipsAnotherLookup() {
        var lookups = 0
        val packages = SeriesPackages {
            lookups++
            "com.example.target"
        }
        val pkg = "com.example.target"
        assertNull(packages.match("日历", pkg, pkg))
        assertEquals(pkg, packages.preflight("日历"))
        assertEquals(pkg, packages.preflight("日历"))
        assertEquals(pkg, packages.match("日历", pkg, pkg))
        assertNull(packages.match("时钟", pkg, pkg))
        assertNull(SeriesPackages { pkg }.match("日历", pkg, pkg))
        assertEquals(1, lookups)
    }

    @Test fun unknownMismatchedOrUnpinnedAppsCannotUsePreflight() {
        val pkg = "com.example.target"
        val packages = SeriesPackages { if (it == "日历") pkg else " " }
        assertEquals(pkg, packages.preflight("日历"))
        assertNull(packages.preflight("未知"))
        assertNull(packages.match("未知", " ", " "))
        assertNull(packages.match("日历", "com.example.other", pkg))
        assertNull(packages.match("日历", pkg, null))
        assertNull(packages.match("日历", pkg, "com.example.other"))
        assertNull(packages.match("日历", null, pkg))
    }

    @Test fun missingExplicitAppCannotReadOrControlThePreviousApp() {
        for (goal in listOf("打开未安装样例甲，读取当前页面", "打开未安装样例甲，点击帮助")) {
            val plan = checkNotNull(LocalScreenAgent.parse(goal))
            assertEquals(LocalScreenAgent.Verb.OPEN, plan.steps.first().verb)
            assertEquals("未安装样例甲", plan.steps.first().target)
            for (resolved in listOf(null, "", "  ", "another.package")) {
                val failure = checkNotNull(openedAppMismatch("com.android.settings", resolved, 13))
                assertFalse(failure.verified)
                assertEquals(0, failure.completed)
                assertEquals(13, failure.displayId)
                assertFalse(failure.canContinue)
                assertNull(LocalScreenAgent.continuation(plan.steps, failure))
            }
        }
    }

    @Test fun exactAliasesMustResolveToTheSameInstalledPackage() {
        val opened = "com.taobao.taobao"
        for (alias in listOf("淘宝", "手机淘宝", "Taobao", "tb")) {
            val resolved = SolInstantIntentLauncher.resolvePackageName(alias)
            assertEquals(opened, resolved)
            assertNull(openedAppMismatch(opened, resolved, 17))
            assertNotNull(openedAppMismatch("com.android.settings", resolved, 17))
        }
        assertNull(openedAppMismatch(opened, opened, 17))
    }

    @Test fun pinnedDisplayWithoutAKnownForegroundMustStillResolveAnExplicitApp() {
        val failure = checkNotNull(openedAppMismatch(null, null, 13))
        assertFalse(failure.verified)
        assertFalse(failure.canContinue)
        assertEquals(13, failure.displayId)
        assertNull(openedAppMismatch(null, "com.android.settings", 13))
    }

    @Test fun unpinnedCallsWithoutAnAlreadyOpenedAppRetainNormalLaunchResolution() {
        assertNull(openedAppMismatch(null, "com.android.settings", null))
        assertNull(openedAppMismatch(null, null, null))
    }
}
