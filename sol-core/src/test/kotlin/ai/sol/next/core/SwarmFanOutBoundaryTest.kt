package ai.sol.next.core

import ai.sol.next.core.hyper.SolSwarmCoreEngine
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class SwarmFanOutBoundaryTest {
    @Test fun boundedFanOutPreservesOrderAndFailureBeyondSix() = runBlocking {
        val jobs = (1..128).map { SolSwarmCoreEngine.SwarmSubTask(it.toString(), "compute", "x$it") }
        val active = AtomicInteger()
        val peak = AtomicInteger()
        val calls = AtomicInteger()
        suspend fun run(batch: List<SolSwarmCoreEngine.SwarmSubTask>) =
            SolSwarmCoreEngine.executeSwarmFanOut(batch, maxWorkers = 3) {
                calls.incrementAndGet()
                peak.updateAndGet { old -> maxOf(old, active.get()) }
                val count = active.incrementAndGet()
                peak.updateAndGet { old -> maxOf(old, count) }
                try {
                    delay(2)
                    (it.id != "127") to it.id
                } finally { active.decrementAndGet() }
            }
        val result = run(jobs)
        assertEquals(jobs.map { it.id }, result.results.map { it.output })
        assertEquals("127", result.results.single { !it.ok }.id)
        assertTrue(peak.get() in 1..3)
        assertTrue(runCatching { run(jobs + jobs.last()) }.exceptionOrNull() is IllegalArgumentException)
        assertEquals(128, calls.get())
    }
}
