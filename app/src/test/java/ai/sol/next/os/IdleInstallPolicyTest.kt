// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.os

import org.junit.Assert.assertEquals
import org.junit.Test

class IdleInstallPolicyTest {
    @Test fun automaticInstallIsAnIntersectionOfPermissionsConsentAndIdleState() {
        for (sdk in listOf(29, 30, 31, 33, 35, 36, 37)) for (bits in 0..127) {
            fun enabled(bit: Int) = (bits and (1 shl bit)) != 0
            val expected = sdk >= 31 && bits == 39
            assertEquals(expected, IdleInstallPolicy.canStage(sdk, enabled(0), enabled(1), enabled(2),
                enabled(3), enabled(4), enabled(5), enabled(6)))
        }
    }
}
