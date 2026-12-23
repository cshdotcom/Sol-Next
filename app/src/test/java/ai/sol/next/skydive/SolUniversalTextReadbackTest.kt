/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.skydive

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SolUniversalTextReadbackTest {

    @Test
    fun textActionRequiresExactNonPasswordReadback() {
        assertTrue(verifiedUniversalTextReadback("耳机", "耳机", isPassword = false))
        assertTrue(verifiedUniversalTextReadback("a\u00A0b", "a b", isPassword = false))
        assertFalse(verifiedUniversalTextReadback("耳机x", "耳机", isPassword = false))
        assertFalse(verifiedUniversalTextReadback(null, "耳机", isPassword = false))
        assertFalse(verifiedUniversalTextReadback("耳机", "耳机", isPassword = true))
    }
}
