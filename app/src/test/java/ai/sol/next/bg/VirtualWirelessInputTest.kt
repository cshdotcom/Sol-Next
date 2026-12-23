/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.bg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VirtualWirelessInputTest {
    @Test fun keepsLeadingZerosAndSupportsGroupedCodes() {
        for (value in listOf("002367", "002-367", " 002 367 ")) {
            assertEquals("002367", VirtualWirelessInput.code(value))
            assertEquals("002367", VirtualWirelessInput.reply(value)?.code)
            assertNull(VirtualWirelessInput.reply(value)?.pairingPort)
        }
    }

    @Test fun rejectsMalformedCodesInsteadOfStrippingUnrelatedCharacters() {
        for (value in listOf("", "1234", "1234567", "x123456", "123:456", "１２３４５６", "123\n456")) {
            assertNull(VirtualWirelessInput.code(value))
            assertNull(VirtualWirelessInput.reply(value))
        }
    }

    @Test fun parsesOneOptionalPairingPortAndRedactsReply() {
        val reply = requireNotNull(VirtualWirelessInput.reply("000 012 37123"))
        assertEquals("000012", reply.code)
        assertEquals(37123, reply.pairingPort)
        assertFalse(reply.toString().contains("000012"))
        for (bad in listOf("123456 0", "123456 65536", "123456 23 45", "123456 000042", "123456 1.2.3.4:80")) {
            assertNull(VirtualWirelessInput.reply(bad))
        }
    }

    @Test fun acceptsPortsOnlyWithoutHostOrSign() {
        for (good in listOf(1, 12345, 65535)) assertEquals(good, VirtualWirelessInput.port(" $good "))
        for (bad in listOf("", " ", "0", "65536", "+12", "1.2.3.4:40", "12 34", "-20", "000001")) {
            assertNull(VirtualWirelessInput.port(bad))
        }
    }

    @Test fun pairingAndConnectPortsMustDiffer() {
        assertTrue(VirtualWirelessInput.validPorts(null, null))
        assertTrue(VirtualWirelessInput.validPorts(38123, null))
        assertTrue(VirtualWirelessInput.validPorts(null, 40001))
        assertTrue(VirtualWirelessInput.validPorts(38123, 40001))
        assertFalse(VirtualWirelessInput.validPorts(38123, 38123))
        assertFalse(VirtualWirelessInput.validPorts(0, 40001))
        assertFalse(VirtualWirelessInput.validPorts(null, -1))
    }
}
