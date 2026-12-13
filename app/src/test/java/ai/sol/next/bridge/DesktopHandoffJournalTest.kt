package ai.sol.next.bridge

import org.junit.Assert.assertEquals
import org.junit.Test

class DesktopHandoffJournalTest {
    @Test fun missingExitCodeIsNotSuccess() { assertEquals("unverified_receipt",handoffReceiptStatus(true,null)) }
    @Test fun transportOrExecutionFailureNeverSucceeds() {
        assertEquals("failed",handoffReceiptStatus(false,0))
        assertEquals("failed",handoffReceiptStatus(true,9))
        assertEquals("failed",handoffReceiptStatus(false,null))
    }
    @Test fun explicitSuccessfulExitCanBeRecorded() { assertEquals("succeeded",handoffReceiptStatus(true,0)) }
}
