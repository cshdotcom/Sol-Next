package ai.sol.next.superapp

import org.junit.Assert.*
import org.junit.Test

class DeviceHealthReportTest {
    @Test fun measuredTimesIgnoreMissingSamplesAndUseNearestRank() {
        assertNull(DeviceHealthReport.times(listOf(0L,-4L)))
        assertEquals(DeviceHealthReport.Times(4,20,40,40),DeviceHealthReport.times(listOf(40,0,30,20,10)))
        assertEquals(DeviceHealthReport.Times(100,50,95,100),DeviceHealthReport.times((1L..140L).toList()))
    }

    @Test fun onlyNumericVersionSurvivesCliOutput() {
        assertEquals("0.142.3", DeviceHealthReport.cliVersion("ignored\ncodex-cli 0.142.3-nightly\nprivate"))
        assertNull(DeviceHealthReport.cliVersion("private data 0.3.6"))
        assertNull(DeviceHealthReport.cliVersion("codex-cli 2.0.1 token=hidden"))
    }

    @Test fun fixedFormatCannotEchoEndpointOrCommandOutput() {
        val result=DeviceHealthReport("a-private-id",1027,33,1080,2400,true,false,3,
            listOf(DeviceHealthReport.Screen(750,1200,true,false)),true,false,true,false,
            202,DeviceHealthReport.Endpoint.LOCAL,"https://private.invalid/token?key=sensitive",44,
            1,1,12,17,15,null,false).export()
        assertTrue(result.contains("750x1200"))
        assertTrue(result.contains("networkProbe=not_run"))
        assertTrue(result.contains("taskSamples=0"))
        for (value in listOf("https://","private","token","sensitive")) assertFalse(result.contains(value))
    }
}
