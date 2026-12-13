package ai.sol.next.os

import kotlinx.coroutines.Dispatchers

/** Shared limits for bulk work. Leave the device's existing live touch, video and OCR executors independent. */
internal object SolWorkQueues {
    private val processors=Runtime.getRuntime().availableProcessors()
    private val documents=Dispatchers.IO.limitedParallelism((processors/3).coerceIn(1,3))
    private val light=Dispatchers.IO.limitedParallelism(1)
    private val scene=Dispatchers.Default.limitedParallelism(1)
    val documentIo get()=when(SolAdpfEngine.thermalTier.value) {
        SolAdpfEngine.ThermalTier.COOL -> documents
        else -> light
    }
    val sceneAnalysis get()=scene
}
