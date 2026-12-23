// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.auth.SolAccountAuthManager.AuthProvider
import ai.sol.next.auth.SolAccountAuthManager.SolUserAccount
import org.junit.Assert.*
import org.junit.Test

class DotAppearanceTest {
    @Test fun onlyAnExplicitChoiceCanOpenDot() {
        assertFalse(DotAppearance().home)
        for (raw in listOf(null, "", "1/ROUND/BLUE", "1/ROUND/BLUE/true", "1/nonsense/BLUE/1",
            "1/ROUND/removed/1", "0/ROUND/BLUE/1", "1/ROUND/BLUE/1/1", "1/ROUND/BLUE/1\n", "x".repeat(200))) {
            assertEquals(DotAppearance(), DotAppearance.decode(raw))
        }
    }

    @Test fun everyStyleAndLaunchChoiceRoundTripsIndependently() {
        for (shape in DotShape.entries) for (tint in DotTint.entries) for (home in listOf(false, true)) {
            val look = DotAppearance(shape, tint, home)
            assertEquals(look, DotAppearance.decode(look.encode()))
            assertEquals(home, look.copy(shape = DotShape.BLOOM, tint = DotTint.CORAL).home)
            assertEquals(shape, look.copy(home = !home).shape)
            assertEquals(tint, look.copy(home = !home).tint)
        }
    }

    @Test fun accountKeysAreStableOnlyForOneInstallationAndAccount() {
        val uid = "test@example.invalid"
        val own = dotAppearanceKey("phone-a", uid)
        assertTrue(own.matches(Regex("[A-Za-z0-9_-]{43}")))
        assertFalse(own.contains(uid))
        assertEquals(own, dotAppearanceKey("phone-a", uid))
        assertNotEquals(own, dotAppearanceKey("phone-b", uid))
        assertNotEquals(own, dotAppearanceKey("phone-a", "other"))
        val local = mapOf(own to DotAppearance(home = true).encode())
        assertFalse(DotAppearance.decode(local[dotAppearanceKey("phone-a", "other")]).home)
        assertTrue(DotAppearance.decode(local[own]).home)
    }

    @Test fun noOldSessionEvenIfAccountFieldsAreEqual() {
        val a = SolUserAccount("test-a", AuthProvider.EMAIL, "A", loggedInAtMs = 42L, sessionToken = "mock")
        assertTrue(dotAppearanceCurrent(a, a))
        assertFalse(dotAppearanceCurrent(a, a.copy()))
        assertFalse(dotAppearanceCurrent(a, a.copy(uid = "test-b")))
        assertFalse(dotAppearanceCurrent(a, null))
        assertFalse(dotAppearanceCurrent(null, null))
        for (invalid in listOf(a.copy(loggedInAtMs = 0), a.copy(uid = " "), a.copy(sessionToken = ""),
            a.copy(sessionToken = "mock token"), a.copy(sessionToken = "t".repeat(8193)))) {
            assertFalse(dotAppearanceCurrent(invalid, invalid))
        }
    }
}
