// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import ai.sol.next.auth.sameInferenceSession
import ai.sol.next.auth.SolAccountAuthManager.AuthProvider
import ai.sol.next.auth.SolAccountAuthManager.SolUserAccount
import org.junit.Assert.*
import org.junit.Test

class InferenceSessionTest {
    private val original = SolUserAccount("user", AuthProvider.USERNAME, "A", loggedInAtMs = 1, sessionToken = "fixture")

    @Test fun profileRefreshPreservesOnlyCosmeticUpdates() {
        assertTrue(original.sameInferenceSession(original))
        assertTrue(original.sameInferenceSession(original.copy(displayName = "B", avatarInitial = "B")))
        assertTrue(null.sameInferenceSession(null))
        assertFalse(original.sameInferenceSession(null))
        assertFalse(null.sameInferenceSession(original))
        for (other in listOf(
            original.copy(uid = "other"), original.copy(loggedInAtMs = 2),
            original.copy(sessionToken = "new"), original.copy(provider = AuthProvider.EMAIL),
            original.copy(plan = "changed"), original.copy(entitlements = emptyList()),
            original.copy(hasPassword = false), original.copy(email = "new@example.test"),
            original.copy(phoneMasked = "changed"),
        )) assertFalse(original.sameInferenceSession(other))
    }
}
