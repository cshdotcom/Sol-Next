// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import org.junit.Assert.*
import org.junit.Test

class MobileDisplayLoadTest {
    @Test fun hiddenDisplayWaitsForFocusAndActivityToSettle() {
        fun idle(hidden:Long=1L,input:Long=0L,launch:Long=0L,frames:Boolean=false,
            interactive:Boolean=false,manual:Boolean=false,continuous:Boolean=false) =
            MobileDisplayLoad.canSleep(20_000L,hidden,input,launch,frames,interactive,manual,continuous)
        assertTrue(idle())
        assertFalse(idle(hidden=0L))
        assertFalse(idle(hidden=17_001L))
        assertTrue(idle(hidden=17_000L))
        assertFalse(idle(input=10_000L))
        assertFalse(idle(launch=8_000L))
        assertTrue(idle(input=9_999L,launch=7_999L))
        assertFalse(idle(frames=true))
        assertFalse(idle(interactive=true))
        assertFalse(idle(manual=true))
        assertFalse(idle(continuous=true))
    }

    @Test fun staticAppStaysAwakeInIndependentGroupWithoutDemandingFrames() {
        val slow = MobileDisplayLoad.canSleep(300_000L, 1L, 1L, 1L, false, false, false, false)
        assertTrue(slow)
        assertTrue(MobileDisplayLoad.needsWakeLease(slow, hosted = true, independentGroup = true))
        assertFalse(MobileDisplayLoad.needsWakeLease(slow, hosted = true, independentGroup = false))
        assertFalse(MobileDisplayLoad.needsWakeLease(slow, hosted = false, independentGroup = true))
        assertTrue(MobileDisplayLoad.needsWakeLease(false, hosted = false, independentGroup = false))
    }

    @Test fun hostedAppsSurvivePressureUntilRemovedWithoutTrustingStalePackages() {
        for (state in SolVirtualDisplay.DisplayContentState.entries) {
            fun hosted(pkg: String, alive: Boolean = true) = MobileDisplayLoad.hostsApp(alive, state, pkg, "owner")
            assertFalse(hosted("other", alive = false))
            for (pkg in listOf("", " ", "owner", "android", "com.android.systemui")) assertFalse(hosted(pkg))
            val empty = state == SolVirtualDisplay.DisplayContentState.STANDBY_EMPTY ||
                state == SolVirtualDisplay.DisplayContentState.TASK_MOVED_OR_EMPTY
            assertEquals(!empty, hosted("other"))
        }
    }

    @Test fun wakeLeaseOfSiblingSurvivesHideDestroyAndLateCallbacks() {
        val leases = DisplayWakeLeases()
        assertFalse(leases.change(0, true))
        for (id in 1..4) { leases.add(id); assertTrue(leases.change(id,true)) }
        for (id in 1..3) { assertTrue(leases.change(id,false)); assertTrue(leases.anyAwake) }
        assertFalse(leases.change(2,false))
        assertTrue(leases.isAwake(4))
        leases.remove(4)
        assertFalse(leases.anyAwake)
        assertFalse(leases.change(4,true))
        assertTrue(leases.change(2,true))
        assertTrue(leases.anyAwake)
        leases.clear()
        assertFalse(leases.change(2,true))
        assertFalse(leases.anyAwake)
    }

    @Test fun onlyRestorePreviouslyAttachedScreensInUse() {
        for (mask in 0..15) {
            val result = MobileDisplayLoad.restoreOnConnect(mask and 8!=0, mask and 4!=0,
                mask and 2!=0, mask and 1!=0)
            assertEquals(mask in 9..15, result)
        }
    }

    @Test fun provisioningIsBoundedEvenOnLargeCpus() {
        assertEquals(1,MobileDisplayLoad.provisioningThreads(0))
        assertEquals(1,MobileDisplayLoad.provisioningThreads(4))
        assertEquals(2,MobileDisplayLoad.provisioningThreads(8))
        assertEquals(2,MobileDisplayLoad.provisioningThreads(128))
    }
}
