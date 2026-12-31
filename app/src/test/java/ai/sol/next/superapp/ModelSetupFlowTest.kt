// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.superapp

import ai.sol.next.core.net.SolProviderGateway as Gateway
import ai.sol.next.superapp.ModelSetupFlow as Setup
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ModelSetupFlowTest {
    private val google = ModelSetupAdvisor.Provider.GOOGLE
    private val catalog = Gateway.ModelsFetchResult(true,
        listOf("gemini-2.5-flash", "gemini-2.5-pro", "gemini-2.5-flash-image"))

    @Test fun verifyBeforeCommitAndPreserveFirstOnInaccessibleAlternative() = runBlocking {
        for (allowed in listOf(true, false)) {
            val tested = mutableListOf<String>()
            val saved = mutableListOf<String>()
            val stages = mutableListOf<Setup.Stage>()
            val result = Setup.run(google, "fake-credential", "balanced", { true }, { stages += it }, { catalog }, {
                tested += it.first()
                assertFalse(it.any { id -> "image" in id })
                if (tested.size == 1) ModelSetupProbe.Result(it[1])
                else if (allowed) ModelSetupProbe.Result(it.single())
                else ModelSetupProbe.Result(failure = ModelSetupProbe.Failure.MODEL)
            }, { model, _, protocol ->
                assertEquals(google.protocol, protocol)
                saved += model
                true
            })
            assertEquals(2, tested.size)
            assertNull(result.issue)
            assertEquals(tested[if (allowed) 1 else 0], saved.single())
            assertEquals(Setup.Stage.entries.toList(), stages)
        }
    }

    @Test fun noWritesAfterBadKeyFailedTrialOrAccountChange() = runBlocking {
        val issues = listOf(Setup.Issue.CREDENTIAL, Setup.Issue.CHANGED, Setup.Issue.QUOTA,
            Setup.Issue.CATALOG, Setup.Issue.NO_MATCH)
        for (problem in issues) {
            var same = true
            var requests = 0
            val result = Setup.run(google, "fake-credential",
                if (problem == Setup.Issue.NO_MATCH) "free" else "balanced",
                { same }, {}, {
                    when (problem) {
                        Setup.Issue.CREDENTIAL -> Gateway.ModelsFetchResult(false, message = "HTTP 401")
                        Setup.Issue.CATALOG -> Gateway.ModelsFetchResult(false)
                        else -> catalog
                    }
                }, { options ->
                    requests++
                    if (problem == Setup.Issue.CHANGED) {
                        same = false
                        ModelSetupProbe.Result(options.first())
                    } else ModelSetupProbe.Result(failure = ModelSetupProbe.Failure.QUOTA)
                }, { _, _, _ -> error("unsafe save") })
            assertEquals(problem, result.issue)
            assertEquals(if (problem in setOf(Setup.Issue.CHANGED, Setup.Issue.QUOTA)) 1 else 0, requests)
        }
    }

    @Test fun credentialsOfRelaysAreNeverReusedForOfficialServices() {
        val p = SolCcSwitchStore.ProviderProfile(id = "saved", name = "example", kind = "gemini",
            baseUrl = google.baseUrl, apiKey = "fake-credential", protocol = google.protocol)
        assertEquals(google, Setup.savedProvider(p))
        assertNull(Setup.savedProvider(p.copy(baseUrl = "https://relay.invalid/v1beta")))
        assertNull(Setup.savedProvider(p.copy(baseUrl = google.baseUrl + "?api_key=abc")))
        assertNull(Setup.savedProvider(p.copy(builtInRelay = true)))
    }

    @Test fun savedCustomKeepsTheExactChatRouteAndNeverFallsBackToOtherSlots() {
        val profile = SolCcSwitchStore.ProviderProfile(
            id = "custom1", name = "Chat", kind = "custom", baseUrl = "https://relay.test:8443/vendor/v1",
            protocol = Gateway.PROTO_OPENAI_RESPONSES, apiKey = "fixture-credential",
            chatModel = "vendor/Custom-7B:trial", visionModel = "other", endpoints = listOf("https://other.test/v1"),
        )
        val saved = checkNotNull(Setup.savedCustom(profile))
        assertEquals(profile.baseUrl, saved.baseUrl)
        assertEquals(profile.chatModel, saved.model)
        assertEquals(Gateway.PROTO_AUTO, saved.protocol)
        assertTrue(profile.apiKey == saved.key)
        assertFalse(saved.toString().contains(profile.apiKey))
        assertNull(Setup.savedProvider(profile))
        for (bad in listOf(
            profile.copy(chatModel = ""), profile.copy(chatModel = "../private"),
            profile.copy(chatModel = "vendor/" + profile.apiKey), profile.copy(apiKey = ""),
            profile.copy(apiKey = "sk-proj-" + profile.apiKey), profile.copy(apiKey = "AQ." + profile.apiKey),
            profile.copy(baseUrl = google.baseUrl), profile.copy(baseUrl = "http://remote.test/v1"),
            profile.copy(baseUrl = profile.baseUrl + "?v=1"), profile.copy(baseUrl = profile.baseUrl + "/" + profile.apiKey),
            profile.copy(protocol = "not-a-wire"), profile.copy(id = "settings_mirror"),
            profile.copy(id = "managed:codex-go"), profile.copy(id = "relay_sol_deepseek_trial"),
            profile.copy(id = "relay_newapi"), profile.copy(id = "relay_sub2api"), profile.copy(builtInRelay = true),
        )) assertNull(Setup.savedCustom(bad))
    }

    @Test fun relayHealthCheckAcceptsOnlyTheUsersOwnProfile() {
        for (mode in listOf(Gateway.PROTO_NEWAPI, Gateway.PROTO_SUB2API)) {
            val p = SolCcSwitchStore.ProviderProfile(
                id = "user-config", name = "Relay", kind = "custom", baseUrl = "https://relay.test/team/v1",
                apiKey = "fixture-credential", chatModel = "ywd/z-ai/glm-5.3-flash", protocol = mode,
            )
            val saved = checkNotNull(Setup.savedCustom(p))
            assertEquals(mode, saved.protocol)
            assertEquals(p.chatModel, saved.model)
            assertEquals(p.baseUrl, saved.baseUrl)
            for (reserved in listOf("relay_newapi", "relay_sub2api", "managed:relay", "builtin_relay")) {
                assertNull(Setup.savedCustom(p.copy(id = reserved)))
            }
            assertNull(Setup.savedCustom(p.copy(builtInRelay = true)))
            assertNull(Setup.savedCustom(p.copy(baseUrl = google.baseUrl)))
            assertNull(Setup.savedCustom(p.copy(apiKey = "sk-proj-" + p.apiKey)))
        }
    }

    @Test fun recommendationsRemainAdaptiveEvenWhenAnOldWireWasSaved() = runBlocking {
        for (mode in listOf(Gateway.PROTO_AUTO, Gateway.PROTO_NEWAPI, Gateway.PROTO_SUB2API, Gateway.PROTO_OPENAI)) {
            for (verified in listOf(true, false)) {
                val draft = CustomSetup.Draft("https://relay.test/team/v1", mode, "test-only-key", "", "fast")
                val models = listOf("group/fast-mini", "group/pro")
                val calls = mutableListOf<String>()
                val result = Setup.run(null, draft.key, draft.preference, { true }, {},
                    { Gateway.ModelsFetchResult(true, models) },
                    { choices ->
                        calls += choices.first()
                        when {
                            choices.size == 2 -> ModelSetupProbe.Result(choices[1], protocol = Gateway.PROTO_OPENAI_RESPONSES)
                            verified -> ModelSetupProbe.Result(choices.single(), protocol = Gateway.PROTO_OPENAI)
                            else -> ModelSetupProbe.Result(failure = ModelSetupProbe.Failure.MODEL)
                        }
                    }, { model, _, protocol ->
                        assertEquals(models[if (verified) 1 else 0], model)
                        val expected = if (mode == Gateway.PROTO_OPENAI) Gateway.PROTO_AUTO else mode
                        assertEquals(expected, protocol)
                        true
                    }, draft)
                assertNull(result.issue)
                assertEquals(models, calls)
            }
        }
    }

    @Test fun diagnosisChecksTheExactSavedModelOnlyOnce() = runBlocking {
        for (model in listOf("gemini-2.5-flash", "vendor/model-4:free", "my-model")) {
            var calls = 0
            val result = Setup.diagnose(model, { true }) { choices ->
                calls++
                assertEquals(listOf(model), choices)
                ModelSetupProbe.Result(model)
            }
            assertEquals(1, calls)
            assertEquals(Setup.Outcome(model = model, count = 1), result)
        }
    }

    @Test fun diagnosisRejectsStaleResultsAndMismatchedReplies() = runBlocking {
        val id = "my-deployment"
        assertEquals(Setup.Issue.CHANGED, Setup.diagnose(id, { false }) { error("must not run") }.issue)
        assertEquals(Setup.Issue.NO_MATCH, Setup.diagnose("bad?id", { true }) { error("must not run") }.issue)
        var current = true
        val changed = Setup.diagnose(id, { current }) {
            current = false
            ModelSetupProbe.Result(id)
        }
        assertEquals(Setup.Issue.CHANGED, changed.issue)
        for (answer in listOf(null, "different")) {
            assertEquals(Setup.Outcome(Setup.Issue.CHAT), Setup.diagnose(id, { true }) { ModelSetupProbe.Result(answer) })
        }
    }

    @Test fun diagnosisReportsProbeFailuresWithoutRetryOrCredentialDetails() = runBlocking {
        val expected = mapOf(
            ModelSetupProbe.Failure.AUTH to Setup.Issue.CREDENTIAL, ModelSetupProbe.Failure.QUOTA to Setup.Issue.QUOTA,
            ModelSetupProbe.Failure.MODEL to Setup.Issue.NO_MATCH, ModelSetupProbe.Failure.NETWORK to Setup.Issue.NETWORK,
            ModelSetupProbe.Failure.INVALID to Setup.Issue.CHAT,
        )
        for ((failure, issue) in expected) {
            var calls = 0
            val result = Setup.diagnose("demo", { true }) {
                calls++
                ModelSetupProbe.Result("demo", failure)
            }
            assertEquals(1, calls)
            assertEquals(Setup.Outcome(issue), result)
        }
        val network = Setup.diagnose("demo", { true }) { throw java.io.IOException("private") }
        assertEquals(Setup.Outcome(Setup.Issue.NETWORK), network)
        try {
            Setup.diagnose("demo", { true }) { throw kotlinx.coroutines.CancellationException("cancelled") }
            fail("cancellation must propagate")
        } catch (_: kotlinx.coroutines.CancellationException) {
            // Caller cancellation is not a failed model check.
        }
    }

    @Test fun customEndpointWithDisabledCatalogUsesOnlyExplicitModel() = runBlocking {
        val draft = checkNotNull(CustomSetup.parse("https://relay.example.org/v1/chat/completions\nsk-example1234567890\nmodel=demo-vision-v2"))
        var tested = 0
        val result = Setup.run(null, draft.key, "balanced", { true }, {},
            { Gateway.ModelsFetchResult(false, message = "HTTP 404") },
            { choices ->
                assertEquals(listOf("demo-vision-v2"), choices)
                tested++
                ModelSetupProbe.Result(choices.single(), protocol = Gateway.PROTO_OPENAI)
            }, { model, _, protocol -> model == "demo-vision-v2" && protocol == Gateway.PROTO_AUTO_CHAT }, draft)
        assertNull(result.issue)
        assertEquals(1, tested)
    }
}
