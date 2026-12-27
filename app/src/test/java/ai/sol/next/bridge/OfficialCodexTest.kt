// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class OfficialCodexTest {
    private val sub = OfficialCodex.subscription()
    private val api = sub.copy(candidate = sub.candidate.copy(profileId = "active_chat_cli"),
        routeSnapshot = sub.routeSnapshot.copy(model = "gpt-fixture", apiKey = "fixture-private"))

    @Test fun isolatedComposerCannotBorrowTheDesktopSubscription() {
        assertNull(pinnedStartRejection(subscription = false))
        val rejection = checkNotNull(pinnedStartRejection(subscription = true))
        assertTrue("普通对话" in rejection && "API" in rejection)
    }

    @Test fun directModeRequiresSubscriptionOrTheOfficialApiEndpoint() {
        assertEquals(OfficialCodex.SUBSCRIPTION, OfficialCodex.mode(sub))
        assertEquals(OfficialCodex.API, OfficialCodex.mode(api))
        assertNull(OfficialCodex.mode(api.copy(routeSnapshot = api.routeSnapshot.copy(apiKey = ""))))
        assertTrue(OfficialCodex.apiEndpoint("https://api.openai.com/v1/responses/"))
        for (url in listOf("http://api.openai.com/v1", "https://api.openai.com.invalid/v1",
            "https://api.openai.com:8443/v1", "https://u@api.openai.com/v1",
            "https://api.openai.com/custom", "https://api.openai.com/v1?x=1",
            "https://generativelanguage.googleapis.com/v1beta/openai")) {
            assertNull(OfficialCodex.mode(api.copy(routeSnapshot = api.routeSnapshot.copy(baseUrl = url))))
        }
    }

    @Test fun nativeAuthUsesCodexCatalogAndNeverMixesApiAndSubscription() {
        for (selected in listOf(sub, api)) {
            val mode = checkNotNull(OfficialCodex.mode(selected))
            val args = SolEmbeddedAgentRuntime.webOverrides(selected.routeSnapshot.model, "medium", 44321,
                File("/tmp/test-codex"), modelCatalog = File("/tmp/stale.json"), official = mode)
            assertTrue("model_provider=\"openai\"" in args)
            assertTrue("forced_login_method=\"${mode.method}\"" in args)
            assertEquals(listOf("openai_base_url=\"\""), args.filter { it.startsWith("openai_base_url=") })
            assertFalse(args.any { it.contains("fixture-private") || it.contains("sol_proxy") ||
                it.startsWith("model_catalog_json=") || it.startsWith("model_reasoning_effort=") })
            if (mode == OfficialCodex.SUBSCRIPTION) {
                assertTrue("cli_auth_credentials_store=\"file\"" in args)
                assertFalse(args.any { it.startsWith("model=") })
            } else {
                assertTrue("cli_auth_credentials_store=\"ephemeral\"" in args)
                assertTrue("model=\"gpt-fixture\"" in args)
                assertTrue("features.api_key_model_discovery=true" in args)
            }
        }
    }

    @Test fun separateAccountsAndCaseSensitiveModelIdsRemainSelectable() {
        val snap = api.routeSnapshot
        val first = ChatEndpoint(snap, false)
        assertEquals(first, ChatEndpoint(snap.copy(baseUrl = snap.baseUrl + "/"), false))
        assertNotEquals(first, ChatEndpoint(snap.copy(apiKey = "second"), false))
        assertNotEquals(first, ChatEndpoint(snap.copy(model = snap.model.uppercase()), false))
        assertFalse(first.toString().contains(snap.apiKey))
    }
}
