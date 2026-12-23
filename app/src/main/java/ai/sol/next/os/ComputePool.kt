// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.os

import ai.sol.next.os.SolAdpfEngine.ThermalTier
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Process-wide limits. Screen count never multiplies the number of CPU workers. */
internal data class ComputePlan(val cpu: Int, val capture: Int, val swarm: Int) {
    companion object {
        fun select(cores: Int, tier: ThermalTier, lowRam: Boolean = false, pressure: Boolean = false): ComputePlan {
            if (pressure) return ComputePlan(1, 1, 1)
            val available = cores.coerceIn(1, if (lowRam) 4 else Int.MAX_VALUE)
            val cpu = (available / 2).coerceIn(1, 4)
            return when (tier) {
                ThermalTier.SEVERE_THROTTLED -> ComputePlan(1, 1, 1)
                ThermalTier.WARM_EFFICIENCY -> ComputePlan((cpu / 2).coerceAtLeast(1), 1, 1)
                ThermalTier.COOL -> ComputePlan(cpu, if (available >= 6) 2 else 1, if (available >= 8) 2 else 1)
            }
        }
    }
}

/**
 * Resize in place so pending continuations retain FIFO order. Running work completes
 * normally when the limit drops. Idle workers retire even with a live dispatcher.
 */
internal class ComputePool(parallelism: Int, factory: ThreadFactory) : ThreadPoolExecutor(
    parallelism, parallelism, 30L, TimeUnit.SECONDS, LinkedBlockingQueue(), factory,
) {
    init { allowCoreThreadTimeOut(true) }

    @Synchronized
    fun resize(limit: Int) {
        require(limit > 0)
        if (limit > maximumPoolSize) maximumPoolSize = limit
        if (corePoolSize != limit) corePoolSize = limit
        if (limit < maximumPoolSize) maximumPoolSize = limit
    }
}
