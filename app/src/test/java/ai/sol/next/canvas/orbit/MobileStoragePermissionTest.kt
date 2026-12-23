// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas.orbit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MobileStoragePermissionTest {
    @Test fun onlyAndroid10AsksForLegacyReadAccessOnDemand() {
        assertEquals("android.permission.READ_EXTERNAL_STORAGE", legacyStorageRequest(29, false))
        for (sdk in 29..37) {
            assertNull(legacyStorageRequest(sdk, true))
            if (sdk >= 30) assertNull(legacyStorageRequest(sdk, false))
        }
    }
}
