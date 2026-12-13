package ai.sol.next.personal
import ai.sol.next.os.DeviceBudget
import ai.sol.next.os.SolAdpfEngine.ThermalTier
import ai.sol.next.os.SolSocProfileEngine
import org.junit.Assert.*
import org.junit.Test

class ComputeBudgetTest {
    @Test fun snapdragonConcurrencyAdaptsToHeatAndForegroundInput() {
        val flagship=SolSocProfileEngine.classify("Qualcomm","SM8750","qcom","sun",8)
        assertEquals(SolSocProfileEngine.Vendor.QUALCOMM_SNAPDRAGON,flagship.vendor)
        val multi=DeviceBudget.select(flagship,ThermalTier.COOL,4,false)
        assertEquals(3,multi.workers)
        assertTrue(multi.ocrThreads<=2)
        assertEquals(1,DeviceBudget.select(flagship,ThermalTier.SEVERE_THROTTLED,4,false).ocrThreads)
        assertEquals(1,DeviceBudget.select(flagship,ThermalTier.COOL,4,true).workers)
    }
}
