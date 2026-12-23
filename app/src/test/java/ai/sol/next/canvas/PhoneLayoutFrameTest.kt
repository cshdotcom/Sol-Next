// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneLayoutFrameTest {
    private fun frame(y: String = "0.075", dark: Boolean = true, available: Boolean = false) =
        """{"type":"layout","dark":$dark,"available":$available,"x":0,"right":1,"y":$y,"bottom":0.9999}"""

    @Test fun allTenThousandthsPreserveTheJsonDoubleToFloatConversion() {
        var count = 0
        val sink = PhoneLayoutSink { dark, available, x, right, y, bottom ->
            assertTrue(dark)
            assertFalse(available)
            assertEquals(0f, x, 0f)
            assertEquals(1f, right, 0f)
            assertEquals((count / 10000.0).toFloat(), y, 0f)
            assertEquals(0.9999.toFloat(), bottom, 0f)
            count++
        }
        for (n in 0..10000) {
            val decimal = when (n) {
                0 -> "0"
                10000 -> "1"
                else -> "0." + n.toString().padStart(4, '0').trimEnd('0')
            }
            assertTrue(dispatchPhoneLayout(frame(decimal), sink))
        }
        assertEquals(10001, count)
    }

    @Test fun repeatedLayoutsAndOrdinaryEventsStayInDeliveryOrder() {
        val delivered = mutableListOf<String>()
        val sink = PhoneLayoutSink { dark, available, _, _, _, _ ->
            delivered += "layout $dark $available"
        }
        val ready = """{"type":"ready"}"""
        val draft = """{"type":"checkpoint","path":"/","draft":"test"}"""
        val send = """{"type":"send","text":"test"}"""
        for (raw in listOf(frame(), ready, frame(), frame(), draft, frame("0.1", false, true), send)) {
            if (!dispatchPhoneLayout(raw, sink)) delivered += raw
        }
        assertEquals(listOf(
            "layout true false", ready, "layout true false", "layout true false", draft,
            "layout false true", send,
        ), delivered)
    }

    @Test fun unknownFieldsDuplicateKeysAndTruncatedFramesFallBackWithoutPublishing() {
        val unexpected = PhoneLayoutSink { _, _, _, _, _, _ -> error("Unexpected layout") }
        val base = frame()
        for (end in base.indices) {
            assertFalse(dispatchPhoneLayout(base.take(end), unexpected))
        }
        for (raw in listOf(
            base + "{}", base.dropLast(1) + ""","type":"send"}""",
            base.dropLast(1) + ""","future":true}""", base.replace("false", "0"),
            base.replace("layout", "browser"), base.replace("right", "x"),
            frame("0.00001"), frame("-0.1"), frame("1.1"), frame("null"), frame("0."),
            frame("00"), frame("NaN"), frame("1e-2"), frame("0.4 "),
        )) {
            assertFalse(raw, dispatchPhoneLayout(raw, unexpected))
        }
    }
}
