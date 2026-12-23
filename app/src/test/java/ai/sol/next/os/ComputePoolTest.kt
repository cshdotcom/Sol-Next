// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.os

import ai.sol.next.os.SolAdpfEngine.ThermalTier
import android.os.PowerManager
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class ComputePoolTest {
    @Test fun budgetReservesRoomForRenderingEvenOnAllBigCores() {
        assertEquals(ComputePlan(4,2,2), ComputePlan.select(8, ThermalTier.COOL))
        assertEquals(ComputePlan(2,1,1), ComputePlan.select(8, ThermalTier.WARM_EFFICIENCY))
        assertEquals(ComputePlan(1,1,1), ComputePlan.select(8, ThermalTier.SEVERE_THROTTLED))
        for (cores in 0..32) {
            val cool = ComputePlan.select(cores, ThermalTier.COOL)
            assertTrue(cool.cpu in 1..4 && cool.cpu <= (cores / 2).coerceAtLeast(1))
            assertTrue(cool.capture in 1..2 && cool.swarm in 1..2)
        }
        assertEquals(ComputePlan(2,1,1), ComputePlan.select(12, ThermalTier.COOL, lowRam=true))
        assertEquals(ComputePlan(1,1,1), ComputePlan.select(12, ThermalTier.COOL, pressure=true))
        val mt = SolSocProfileEngine.classify("MediaTek","MT6991","mt6991","k6991",8)
        assertEquals(2, DeviceBudget.select(mt, ThermalTier.COOL, 4, false, 8).workers)
        assertEquals(1, DeviceBudget.select(mt, ThermalTier.WARM_EFFICIENCY, 4, false, 8).workers)
        assertEquals(1, DeviceBudget.select(mt, ThermalTier.COOL, 4, false, 2).ocrThreads)
        assertSame(SolAdpfEngine.coreTurboDispatcher, SolAdpfEngine.visionOcrDispatcher)
    }

    @Test fun platformStatusAndForecastUseTheMoreConservativeTier() {
        fun tier(headroom: Float?, status: Int?) = SolAdpfEngine.resolveNextThermalTier(
            ThermalTier.COOL, headroom, thermalStatus = status)
        assertEquals(ThermalTier.SEVERE_THROTTLED, tier(0.1f, PowerManager.THERMAL_STATUS_SEVERE))
        assertEquals(ThermalTier.WARM_EFFICIENCY, tier(Float.NaN, PowerManager.THERMAL_STATUS_MODERATE))
        assertEquals(ThermalTier.SEVERE_THROTTLED, tier(0.98f, PowerManager.THERMAL_STATUS_NONE))
        assertEquals(ThermalTier.COOL, SolAdpfEngine.resolveNextThermalTier(
            ThermalTier.SEVERE_THROTTLED, null, thermalStatus = PowerManager.THERMAL_STATUS_NONE))
        assertEquals(ThermalTier.WARM_EFFICIENCY, SolAdpfEngine.resolveNextThermalTier(
            ThermalTier.WARM_EFFICIENCY, null))
    }

    @Test fun shrinkingKeepsQueuedWorkAndCoolingRestoresParallelism() {
        val pool = ComputePool(2, Executors.defaultThreadFactory())
        val release = CountDownLatch(1)
        try {
            val started = CountDownLatch(2)
            repeat(2) { pool.execute { started.countDown(); release.await(5, TimeUnit.SECONDS) } }
            assertTrue(started.await(5, TimeUnit.SECONDS))
            val order = java.util.Collections.synchronizedList(mutableListOf<Int>())
            val queued = (1..4).map { id -> pool.submit { order.add(id) } }
            pool.resize(1)
            release.countDown()
            queued.forEach { it.get(5, TimeUnit.SECONDS) }
            assertEquals(listOf(1,2,3,4), order)
            assertEquals(1, pool.maximumPoolSize)
            pool.resize(4)
            assertEquals(4, pool.corePoolSize)
            assertTrue(pool.allowsCoreThreadTimeOut())
            val restored = CountDownLatch(4)
            val futures = List(4) { pool.submit<Boolean> {
                restored.countDown()
                restored.await(5, TimeUnit.SECONDS)
            } }
            assertTrue(futures.all { it.get(6, TimeUnit.SECONDS) })
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }
}
