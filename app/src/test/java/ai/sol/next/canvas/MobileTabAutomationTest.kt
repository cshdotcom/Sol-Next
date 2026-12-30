// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test

class MobileTabAutomationTest {
    @Test fun onlyTypedActionsAndBoundedSearchTextAreAdmitted() {
        for (op in listOf("read", "reload", "back", "forward")) {
            assertTrue(MobileTabAutomation.valid(op, "", ""))
            assertFalse(MobileTabAutomation.valid(op, "other tab", ""))
        }
        for (op in listOf("eval", "js", "navigate", "submit", "download", "")) {
            assertFalse(MobileTabAutomation.valid(op, "", ""))
        }
        for (direction in listOf("up", "down")) assertTrue(MobileTabAutomation.valid("scroll", direction, ""))
        assertFalse(MobileTabAutomation.valid("scroll", "", ""))
        assertTrue(MobileTabAutomation.valid("fill", "", "晴天"))
        assertFalse(MobileTabAutomation.valid("fill", "", "晴天\n"))
        assertFalse(MobileTabAutomation.valid("fill", "", "x".repeat(257)))
        assertTrue(MobileTabAutomation.valid("click", "展开详情", ""))
        for (label in listOf("", "付款", "删除", "登录", "Send", "Buy now", "Save", "Upload file")) {
            assertFalse(label, MobileTabAutomation.valid("click", label, ""))
        }
    }

    @Test fun checkedDestinationsRejectSecretsUnsafeSchemesAndDownloads() {
        assertNotNull(MobileTabAutomation.safePage("https://example.org/help"))
        for (url in listOf("http://example.org/", "https://127.0.0.1/a", "javascript:void(0)",
            "https://example.org/%64elete", "https://example.org/pay?confirm=true",
            "https://example.org/login", "https://example.org/v.apk", "https://me@example.org/")) {
            assertNull(url, MobileTabAutomation.safePage(url))
        }
    }

    @Test fun modelTextCanOnlyEnterTheFixedFunctionAsJsonData() {
        val url = "https://example.org/"
        val payload = "');alert(1);//\"\\\u2028\u2029"
        val source = MobileTabAutomation.script("fill", "", payload, url)
        val encoded = source.substringAfterLast("\n        (").dropLast(1)
        assertEquals(payload, JSONArray("[$encoded]").getString(2))
        assertFalse('\u2028' in source || '\u2029' in source)
    }

    @Test fun detachedTabCannotRunEvenWithValidAuthorization() = runTest {
        val tab = MobileTabAutomation()
        assertFalse(tab.run("read", "", "") { true }.first)
        tab.takeOver()
        assertFalse(tab.run("click", "帮助", "") { true }.first)
    }
}
