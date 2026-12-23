// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/** Synthetic dialog labels and documentation-only addresses, never captured device data. */
class MobileWirelessAdbParserTest {
    @Test fun traditionalChineseInlineLabelKeepsLeadingZerosAndPrefersDialogPort() {
        val reading = SolWirelessAdb.extractPairingScreen(
            listOf(
                "無線偵錯",
                "IP 位址和連接埠",
                "192.0.2.7:37211",
                "使用配對碼配對裝置",
                "Wi-Fi 配對碼：012 345",
                "IP 位址和連接埠",
                "192.0.2.7 : 41902",
            ),
        )
        assertEquals("012345", reading.code)
        assertEquals(41902, reading.port)
        assertEquals(listOf(41902, 37211), reading.candidatePorts)
        assertFalse(reading.toString().contains("012345"))
        assertFalse(reading.toString().contains("192.0.2.7"))
    }

    @Test fun traditionalTitleOnlyOrdersPortsWithoutInferringAnAuthorizationCode() {
        val reading = SolWirelessAdb.extractPairingScreen(
            listOf("192.0.2.7:37211", "配對裝置", "[2001:db8::7]:41902", "[2001:db8::7]:41902"),
        )
        assertNull(reading.code)
        assertEquals(listOf(41902, 37211), reading.candidatePorts)
    }

    @Test fun twoDifferentLabelsFromOverlappingDialogsAreAmbiguous() {
        val reading = SolWirelessAdb.extractPairingScreen(
            listOf("Wi-Fi 配對碼：000-001", "Pairing code: 000002", "192.0.2.7:41902"),
        )
        assertNull(reading.code)
    }

    @Test fun repeatedLabelAndSeparateValueAgreeAndInvalidPortsAreIgnored() {
        val reading = SolWirelessAdb.extractPairingScreen(
            listOf(
                "Wi-Fi 配對碼",
                "000 012",
                "配對碼：000012",
                "192.0.2.7:0",
                "192.0.2.7:65536",
                "[2001:db8::7]:41902",
                "192.0.2.7:41902",
            ),
        )
        assertEquals("000012", reading.code)
        assertEquals(41902, reading.port)
        assertEquals(listOf(41902), reading.candidatePorts)
        assertEquals("192.0.2.7", reading.host)
    }

    @Test fun multiplePortsWithoutAPairingLabelDoNotSelectATarget() {
        val reading = SolWirelessAdb.extractPairingScreen(
            listOf("無線偵錯", "192.0.2.7:37211", "[2001:db8::7]:41902"),
        )
        assertNull(reading.code)
        assertNull(reading.port)
    }
}
