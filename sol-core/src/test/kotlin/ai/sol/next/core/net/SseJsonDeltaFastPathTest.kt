/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.core.net

import ai.sol.next.core.json.SseJsonDeltaFastPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertSame
import org.junit.Test

class SseJsonDeltaFastPathTest {
    @Test
    fun compiledPathsSelectObjectKeysAndArrayIndexes() {
        val plan = SseJsonDeltaFastPath.compile(listOf("choices.0.delta.content", "meta.0"))
        val fields = SseJsonDeltaFastPath.scan(
            """{"choices":[{"delta":{"content":"hello"}}],"meta":{"0":7}}""",
            plan,
        )!!
        assertEquals("hello", fields[0].string)
        assertEquals("7", fields[1].scalar)
    }

    @Test fun cursorReusesSlotsWithoutSharingPartialOrMalformedResults() {
        val plan = SseJsonDeltaFastPath.compile(listOf("type", "delta", "error", "delta0", "delta1", "delta2"))
        val cursor = SseJsonDeltaFastPath.Cursor(plan)
        val other = SseJsonDeltaFastPath.Cursor(plan)
        val slot = cursor[1]
        assertTrue(cursor.scan("""data: {"delta":"hello","error":null,"delta1":"hi"}""", 6))
        assertEquals("hello", slot.string)
        assertEquals("hi", cursor[4].string)
        assertTrue(cursor.anyFrom(2))
        assertFalse(other[1].present)
        assertFalse(cursor.scan("""{"delta":"ignored","de\u006cta":"duplicate"}"""))
        assertFalse(cursor.anyFrom(0))
        assertNull(slot.string)
        assertTrue(cursor.scan("""{"delta":"\u4f60\u597d\n","error":"null"}"""))
        assertSame(slot, cursor[1])
        assertEquals("你好\n", slot.string)
        assertTrue(cursor.anyFrom(2, ignoreNull = true))
        assertFalse(cursor.scan("[".repeat(100) + "]".repeat(100)))
        assertTrue(cursor.scan("{}"))
        assertFalse(cursor.anyFrom(0))
    }

    @Test fun metadataReuseIsBoundedPerStreamAndNeverSkipsAChangedOrEscapedValue() {
        val plan = SseJsonDeltaFastPath.compile(listOf("type", "model", "delta", "item_id"))
        val reader = SseJsonDeltaFastPath.Cursor(plan)
        val first = """{"type":"response.output_text.delta","model":"m1","delta":"A","item_id":"msg_a"}"""
        assertTrue(reader.scan(first))
        val type = reader[0].string
        val id = reader[3].string
        assertTrue(reader.scan(first.replace("m1", "m10").replace("A", "B")))
        assertSame(type, reader[0].string)
        assertSame(id, reader[3].string)
        assertEquals("m10", reader[1].string)
        assertEquals("B", reader[2].string)
        assertNull(reader[2].previousMetadata)
        assertTrue(reader.scan("""{"item_id":"msg_\u0062","model":"x\"y"}"""))
        assertEquals("msg_b", reader[3].string)
        assertEquals("x\"y", reader[1].string)
        assertFalse(reader.scan("""{"model":"x"y"}"""))
        assertFalse(reader.scan("""{"type":"response.output_text.delta"""))
        assertNull(reader[0].string)
        val other = SseJsonDeltaFastPath.Cursor(plan)
        assertTrue(other.scan("""{"model":"${"x".repeat(256)}"}"""))
        assertNull(other[1].previousMetadata)
    }

    @Test fun strictCursorDistinguishesArraySlotsFromNumericObjectKeys() {
        val cursor = SseJsonDeltaFastPath.Cursor(SseJsonDeltaFastPath.compile(listOf("choices.0.delta.content")))
        assertFalse(cursor.scan("""{"choices":{"0":{"delta":{"content":"bad"}}}}"""))
        assertTrue(cursor.scan("""{"choices":[{"delta":{"content":"ok"}}]}"""))
        assertEquals("ok", cursor[0].string)
    }

    @Test
    fun malformedJsonStillFallsBack() {
        val plan = SseJsonDeltaFastPath.compile(listOf("type", "delta"))
        assertNull(SseJsonDeltaFastPath.scan("""{"type":"response.output_text.delta","delta":]}""", plan))
    }
}
