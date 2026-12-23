package ai.sol.next.os

import ai.sol.next.os.SolPermissionBootstrap.StartupGateStage.*
import org.junit.Assert.assertEquals
import org.junit.Test

class MobileStartupTest {
    @Test fun reviewChecksCannotBeBypassedByAStoredRoute() {
        for (modelReady in listOf(true, false)) {
            assertEquals(LOGIN_REQUIRED, SolPermissionBootstrap.mobileStage(false, false, modelReady))
            assertEquals(LOGIN_REQUIRED, SolPermissionBootstrap.mobileStage(false, true, modelReady))
            assertEquals(PERMISSIONS_REQUIRED, SolPermissionBootstrap.mobileStage(true, false, modelReady))
        }
        assertEquals(MODEL_REQUIRED, SolPermissionBootstrap.mobileStage(true, true, false))
        assertEquals(READY, SolPermissionBootstrap.mobileStage(true, true, true))
    }
}
