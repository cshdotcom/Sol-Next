// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import ai.sol.next.core.net.SolMeshClient
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SolWebSessionTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun accountHomePreservesHistoryAndRejectsLinksToOtherAccounts() {
        val a = SolEmbeddedAgentRuntime.webHome(temp.root, "../user-a")
        val b = SolEmbeddedAgentRuntime.webHome(temp.root, "user-b")
        assertNotEquals(a, b)
        assertEquals(File(temp.root.canonicalFile, "codex-web"), a.parentFile)
        assertTrue(a.name.matches(Regex("[a-f0-9]{64}")))
        assertTrue(File(a, "user-data").isDirectory)
        val history = File(a, ".codex/config.toml").apply { writeText("local preferences") }
        assertEquals(a, SolEmbeddedAgentRuntime.webHome(temp.root, "../user-a"))
        assertEquals("local preferences", history.readText())
        assertFalse(File(b, ".codex/config.toml").exists())
        val link = File(b, ".codex")
        assertTrue(link.delete())
        Files.createSymbolicLink(link.toPath(), history.parentFile.toPath())
        try {
            assertTrue(runCatching { SolEmbeddedAgentRuntime.webHome(temp.root, "user-b") }.isFailure)
        } finally {
            Files.delete(link.toPath())
        }
        assertTrue(runCatching { SolEmbeddedAgentRuntime.webHome(temp.root, " ") }.isFailure)
    }

    @Test fun termuxCanResolvePersonalSkillsWithAndWithoutAnExplicitWorkingDirectory() {
        val a = File(SolEmbeddedAgentRuntime.webHome(temp.root, "a"), ".codex")
        val b = File(SolEmbeddedAgentRuntime.webHome(temp.root, "b"), ".codex")
        val cwd = temp.newFolder("workspace").canonicalFile
        val script = File(a, "skills/jupyter-notebook/scripts/new_notebook.py")
        assertTrue(script.parentFile!!.mkdirs())
        script.writeText("# local helper")
        val env = SolEmbeddedAgentRuntime.termuxCommandEnv(a, null)
        assertEquals(mapOf("CODEX_HOME" to a.path), env)
        assertTrue(File(env.getValue("CODEX_HOME"), "skills/jupyter-notebook/scripts/new_notebook.py").isFile)
        assertEquals(env + ("SOL_EXPECTED_CWD" to cwd.path), SolEmbeddedAgentRuntime.termuxCommandEnv(a, cwd))
        assertEquals(mapOf("SOL_EXPECTED_CWD" to cwd.path), SolEmbeddedAgentRuntime.termuxCommandEnv(null, cwd))
        assertTrue(SolEmbeddedAgentRuntime.termuxCommandEnv(null, null).isEmpty())
        val link = File(b, "skills").toPath()
        Files.createSymbolicLink(link, File(a, "skills").toPath())
        try {
            assertTrue(runCatching { SolEmbeddedAgentRuntime.termuxCommandEnv(b, null) }.isFailure)
        } finally {
            Files.delete(link)
        }
    }

    @Test fun appServerConfigurationUsesOnlyLocalProxyAndTrustsOnePath() {
        val cwd = File("/data/user/0/ai.sol.next.aurora/files/sol_workbench")
        val args = SolEmbeddedAgentRuntime.webOverrides("deepseek-flash", "high", 34567, cwd)
        val entries = args.chunked(2).map {
            assertEquals("-c", it.first())
            it[1]
        }
        assertTrue("model=\"deepseek-flash\"" in entries)
        assertTrue("model_reasoning_effort=\"high\"" in entries)
        assertTrue("approval_policy=\"never\"" in entries)
        assertTrue("sandbox_mode=\"danger-full-access\"" in entries)
        assertTrue("features.shell_tool=true" in entries)
        assertTrue("features.unified_exec=true" in entries)
        assertEquals(listOf("features.code_mode.direct_only_tool_namespaces=[\"mcp__sol_bridge\"]"),
            entries.filter { it.startsWith("features.code_mode.") })
        assertTrue("features.shell_snapshot=false" in entries)
        assertTrue(entries.any { "sol_termux_exec" in it && "sol_vscreen_exec" in it && "sol_device_shell" in it })
        assertTrue(entries.any { "\$CODEX_HOME/skills" in it && "bash" in it && "python3" in it })
        val projectsEntry = entries.single { it.startsWith("projects=") }
        assertTrue(projectsEntry, "\"$cwd\" = { trust_level = \"trusted\" }" in projectsEntry)
        assertTrue(projectsEntry, "\"/\" = { trust_level = \"trusted\" }" in projectsEntry)
        assertTrue(projectsEntry, "\"/sdcard\" = { trust_level = \"trusted\" }" in projectsEntry)
        assertTrue(projectsEntry, "\"/storage/emulated/0\" = { trust_level = \"trusted\" }" in projectsEntry)
        assertTrue(projectsEntry, "\"/data/local/tmp\" = { trust_level = \"trusted\" }" in projectsEntry)
        assertTrue("model_providers.sol_proxy.base_url=\"http://127.0.0.1:34567/v1\"" in entries)
        assertTrue("model_providers.sol_proxy.env_key=\"SOL_RT_PROXY_TOKEN\"" in entries)
        assertTrue("model_providers.sol_proxy.requires_openai_auth=false" in entries)
        assertTrue("mcp_servers.sol_bridge.url=\"http://127.0.0.1:34567/mcp\"" in entries)
        assertTrue("mcp_servers.sol_bridge.bearer_token_env_var=\"SOL_RT_PROXY_TOKEN\"" in entries)
        assertTrue("shell_environment_policy.exclude=[\"SOL_RT_PROXY_TOKEN\", \"SOL_WEB_*\", \"CODEX_WEB_*\"]" in entries)
        assertTrue("mcp_servers.sol_bridge.tool_timeout_sec=330" in entries)
        assertFalse(entries.any { "workspace-write" in it || "on-request\"" in it })
        assertTrue(runCatching { SolEmbeddedAgentRuntime.webOverrides("m\nxy", "high", 34567, cwd) }.isFailure)
        assertTrue(runCatching { SolEmbeddedAgentRuntime.webOverrides("m", "high", 34567, File("/")) }.isFailure)
    }

    @Test fun ordinaryChatDistinguishesAdviceOneTimeActionsAndAuthorizedSchedules() {
        val entries = SolEmbeddedAgentRuntime.webOverrides("deepseek-flash", "medium", 34567, temp.root)
            .chunked(2).map { it[1] }
        assertTrue("mcp_servers.sol_bridge.required=true" in entries)
        val instructions = entries.single { it.startsWith("developer_instructions=") }
        for (clause in listOf(
            "need not say 虚拟屏 or switch modes", "怎么在淘宝搜索耳机 without operating the phone",
            "帮我在淘宝搜索耳机", "automatically call the listed sol_bridge tool ending in sol_vscreen_exec",
            "omit screen for automatic selection", "sol_task_bridge schedule directly",
            "requires human confirmation", "omit screen so the core atomically creates the exact next slot",
            "without asking the user to choose screen IDs", "within its supported capacity",
        )) assertTrue(clause, clause in instructions)
    }

    @Test fun fullAccessAcceptsExplicitAndRelativeDeviceDirectoriesWithoutWorkspaceJail() {
        val workspace = temp.newFolder("project").canonicalFile
        val external = temp.newFolder("Downloads").canonicalFile
        assertEquals(external, SolEmbeddedAgentRuntime.resolveTermuxCwd(workspace, external.path, true))
        assertEquals(external, SolEmbeddedAgentRuntime.resolveTermuxCwd(workspace, external.path))
        assertEquals(external, SolEmbeddedAgentRuntime.resolveTermuxCwd(workspace, "../Downloads"))
        assertTrue(runCatching { SolEmbeddedAgentRuntime.resolveTermuxCwd(workspace, external.path, allowDevicePath = false) }.isFailure)
        assertTrue(runCatching { SolEmbeddedAgentRuntime.resolveTermuxCwd(workspace, "${external.path}/missing", true) }.isFailure)
        val toolNames = SolEmbeddedAgentRuntime.buildMcpToolsList().mapNotNull {
            (it as? kotlinx.serialization.json.JsonObject)?.get("name")?.toString()?.trim('"')
        }
        assertTrue("sol_device_shell must be exposed for full-phone shell execution", "sol_device_shell" in toolNames)
    }

    @Test fun webAndEphemeralSessionsDisableImplicitRequestAndSamplingReplay() {
        val args = SolEmbeddedAgentRuntime.webOverrides("deepseek-flash", "high", 34567, temp.root)
        val entries = args.chunked(2).map { it[1] }
        val limits = listOf(
            "features.unbounded_connection_retries=false",
            "model_providers.sol_proxy.request_max_retries=0",
            "model_providers.sol_proxy.stream_max_retries=0",
        )
        for (limit in limits) {
            assertEquals(listOf(limit), entries.filter { it.startsWith(limit.substringBefore('=') + "=") })
        }
        assertTrue("mcp_servers.sol_bridge.tool_timeout_sec=330" in entries)
        val instructions = entries.single { it.startsWith("developer_instructions=") }
        for (state in listOf("paused", "awaiting_confirmation", "disconnected", "protected", "awaiting_receipt")) {
            assertTrue(state, state in instructions)
        }
        assertTrue("without polling or resuming" in instructions)
        assertTrue("submitted=false retryable=true" in instructions)
        for (planOnly in listOf(true, false)) {
            val local = SolEmbeddedAgentRuntime.buildLocalRuntimeToml(
                "model", "low", 34567, "", "test", planOnlyNoMcp = planOnly,
            )
            val localEntries = SolEmbeddedAgentRuntime.commandOverrides(local).chunked(2).map { it[1] }
            for (limit in limits) assertEquals(listOf(limit), localEntries.filter { it.startsWith(limit.substringBefore('=') + "=") })
        }
    }

    @Test fun oneShotInferenceKeepsUtf8PayloadAndLegacyRequestsRemainReplayable() {
        val text = """{"input":"屏幕任务"}"""
        for (oneShot in listOf(true, false)) {
            val body = SolEmbeddedAgentRuntime.modelRequestBody(text, oneShot)
            assertEquals(oneShot, body.isOneShot())
            assertEquals("application/json; charset=utf-8", body.contentType().toString())
            assertEquals(text.toByteArray().size.toLong(), body.contentLength())
            assertEquals(text, okio.Buffer().also { body.writeTo(it) }.readUtf8())
        }
    }

    @Test fun desktopDefaultsFollowSystemLanguageAndDoNotOverwriteUserPreferences() {
        val cwd = temp.newFolder("workspace").canonicalFile
        val codex = File(SolEmbeddedAgentRuntime.webHome(temp.root, "owner"), ".codex")
        SolEmbeddedAgentRuntime.configureWebDesktop(codex, cwd)
        val config = File(codex, "config.toml")
        val text = config.readText()
        assertTrue(File(cwd, "tasks").isDirectory)
        assertFalse("Fresh install must follow system language (no hardcoded localeOverride)", "localeOverride" in text)
        assertTrue("projectlessWorkspaceRoot = \"$cwd/tasks\"" in text)
        assertFalse("api_key" in text || "model_provider" in text || "mcp_servers" in text)
        config.writeText("custom")
        SolEmbeddedAgentRuntime.configureWebDesktop(codex, cwd)
        assertEquals("custom", config.readText())
    }

    @Test fun desktopLocaleOverrideRoundTripsAndClearsCleanly() {
        val cwd = temp.newFolder("workspace-locale").canonicalFile
        val codex = File(SolEmbeddedAgentRuntime.webHome(temp.root, "owner-locale"), ".codex")
        SolEmbeddedAgentRuntime.configureWebDesktop(codex, cwd, initialLocaleOverride = "ja-JP")
        assertEquals("ja-JP", SolEmbeddedAgentRuntime.readWebDesktopLocaleOverride(codex))
        SolEmbeddedAgentRuntime.writeWebDesktopLocaleOverride(codex, "es-419")
        assertEquals("es-419", SolEmbeddedAgentRuntime.readWebDesktopLocaleOverride(codex))
        SolEmbeddedAgentRuntime.writeWebDesktopLocaleOverride(codex, null)
        assertEquals(null, SolEmbeddedAgentRuntime.readWebDesktopLocaleOverride(codex))
        val text = File(codex, "config.toml").readText()
        assertFalse("localeOverride" in text)
        assertTrue("projectlessWorkspaceRoot = \"$cwd/tasks\"" in text)
    }

    @Test fun desktopLocaleTomlHandlesQuotedHeadersDottedKeysQuotedKeysInlineTablesAndMultilineStrings() {
        val codex = File(SolEmbeddedAgentRuntime.webHome(temp.root, "owner-toml-variants"), ".codex")
        val config = File(codex, "config.toml")

        // 1. Quoted table header ["desktop"]
        config.writeText(
            """
            ["desktop"]
            localeOverride = "ja-JP" # user preference
            conversationDetailMode = "STEPS_PROSE"
            """.trimIndent() + "\n",
        )
        assertEquals("ja-JP", SolEmbeddedAgentRuntime.readWebDesktopLocaleOverride(codex))
        assertTrue(SolEmbeddedAgentRuntime.writeWebDesktopLocaleOverride(codex, "fr-FR"))
        assertEquals("fr-FR", SolEmbeddedAgentRuntime.readWebDesktopLocaleOverride(codex))
        assertEquals(1, Regex("""\[.*desktop.*]""").findAll(config.readText()).count())
        assertTrue(SolEmbeddedAgentRuntime.writeWebDesktopLocaleOverride(codex, null))
        assertNull(SolEmbeddedAgentRuntime.readWebDesktopLocaleOverride(codex))
        assertTrue("conversationDetailMode = \"STEPS_PROSE\"" in config.readText())
        assertFalse("localeOverride" in config.readText())

        // 2. Single-quoted header ['desktop'] and quoted key 'localeOverride'
        config.writeText(
            """
            ['desktop']
            'localeOverride' = 'ko-KR'
            keepMe = true
            """.trimIndent() + "\n",
        )
        assertEquals("ko-KR", SolEmbeddedAgentRuntime.readWebDesktopLocaleOverride(codex))
        assertTrue(SolEmbeddedAgentRuntime.writeWebDesktopLocaleOverride(codex, null))
        assertNull(SolEmbeddedAgentRuntime.readWebDesktopLocaleOverride(codex))
        assertTrue("keepMe = true" in config.readText())

        // 3. Quoted key inside [desktop]
        config.writeText(
            """
            [desktop]
            "localeOverride" = "ja-JP"
            other = 42
            """.trimIndent() + "\n",
        )
        assertEquals("ja-JP", SolEmbeddedAgentRuntime.readWebDesktopLocaleOverride(codex))
        assertTrue(SolEmbeddedAgentRuntime.writeWebDesktopLocaleOverride(codex, "de-DE"))
        assertEquals("de-DE", SolEmbeddedAgentRuntime.readWebDesktopLocaleOverride(codex))
        assertEquals(1, Regex("localeOverride").findAll(config.readText()).count())
        assertTrue(SolEmbeddedAgentRuntime.writeWebDesktopLocaleOverride(codex, null))
        assertNull(SolEmbeddedAgentRuntime.readWebDesktopLocaleOverride(codex))
        assertTrue("other = 42" in config.readText())

        // 4. Dotted keys: desktop.localeOverride and "desktop"."localeOverride"
        config.writeText(
            """
            desktop.conversationDetailMode = "STEPS_PROSE"
            "desktop"."localeOverride" = "ja-JP"
            """.trimIndent() + "\n",
        )
        assertEquals("ja-JP", SolEmbeddedAgentRuntime.readWebDesktopLocaleOverride(codex))
        assertTrue(SolEmbeddedAgentRuntime.writeWebDesktopLocaleOverride(codex, null))
        assertNull(SolEmbeddedAgentRuntime.readWebDesktopLocaleOverride(codex))
        assertTrue("desktop.conversationDetailMode = \"STEPS_PROSE\"" in config.readText())
        // Re-adding when root dotted desktop.* exists must not emit conflicting [desktop] table header
        assertTrue(SolEmbeddedAgentRuntime.writeWebDesktopLocaleOverride(codex, "es-419"))
        assertEquals("es-419", SolEmbeddedAgentRuntime.readWebDesktopLocaleOverride(codex))
        assertFalse("[desktop]" in config.readText())
        assertTrue(SolEmbeddedAgentRuntime.DesktopLocaleToml.parse(config.readText()).let { it.valid && !it.hasDuplicates })

        // 5. Inline table desktop = { ... }
        config.writeText("desktop = { conversationDetailMode = \"STEPS_PROSE\", \"localeOverride\" = \"ja-JP\" }\n")
        assertEquals("ja-JP", SolEmbeddedAgentRuntime.readWebDesktopLocaleOverride(codex))
        assertTrue(SolEmbeddedAgentRuntime.writeWebDesktopLocaleOverride(codex, "pt-PT"))
        assertEquals("pt-PT", SolEmbeddedAgentRuntime.readWebDesktopLocaleOverride(codex))
        assertFalse("[desktop]" in config.readText())
        assertTrue(SolEmbeddedAgentRuntime.writeWebDesktopLocaleOverride(codex, null))
        assertNull(SolEmbeddedAgentRuntime.readWebDesktopLocaleOverride(codex))
        assertTrue("conversationDetailMode = \"STEPS_PROSE\"" in config.readText())

        // 6. Multiline strings containing fake [desktop] headers & localeOverride lines
        val multilineDoc =
            """
            [notes]
            basic = ""${'"'}
            [desktop]
            localeOverride = "zh-CN"
            ""${'"'}
            literal = '''
            [desktop]
            localeOverride = "zh-CN"
            '''
            """.trimIndent() + "\n"
        config.writeText(multilineDoc)
        assertNull(
            "Fake [desktop] inside multiline strings must never be read as localeOverride",
            SolEmbeddedAgentRuntime.readWebDesktopLocaleOverride(codex),
        )
        assertTrue(SolEmbeddedAgentRuntime.writeWebDesktopLocaleOverride(codex, "ja-JP"))
        assertEquals("ja-JP", SolEmbeddedAgentRuntime.readWebDesktopLocaleOverride(codex))
        assertTrue("Fake multiline basic content must stay intact", "localeOverride = \"zh-CN\"" in config.readText())
        assertTrue(SolEmbeddedAgentRuntime.writeWebDesktopLocaleOverride(codex, null))
        assertNull(SolEmbeddedAgentRuntime.readWebDesktopLocaleOverride(codex))
        assertTrue("Fake multiline literal content must stay intact", "literal = '''" in config.readText())
        assertTrue(SolEmbeddedAgentRuntime.DesktopLocaleToml.parse(config.readText()).let { it.valid && !it.hasDuplicates })

        // 7. CRLF preservation & malformed TOML safety (never corrupts broken files)
        config.writeText("[desktop]\r\nlocaleOverride = \"ja-JP\"\r\nkeep = 1\r\n")
        assertTrue(SolEmbeddedAgentRuntime.writeWebDesktopLocaleOverride(codex, "ko-KR"))
        assertTrue("\r\n" in config.readText())
        assertEquals("ko-KR", SolEmbeddedAgentRuntime.readWebDesktopLocaleOverride(codex))

        val broken = "[desktop\nunterminated = \"abc\n"
        config.writeText(broken)
        assertFalse(SolEmbeddedAgentRuntime.writeWebDesktopLocaleOverride(codex, "ja-JP"))
        assertEquals(broken, config.readText())
    }

    @Test fun desktopLocaleTomlTracksArrayOfTablesElementAncestryForNestedSubtables() {
        val codex = File(SolEmbeddedAgentRuntime.webHome(temp.root, "owner-array-subtables"), ".codex")
        val config = File(codex, "config.toml")
        val docWithArraySubtables =
            """
            [[profiles]]
            name = "alpha"
            [profiles.options]
            debug = true
            retries = 1

            [[profiles]]
            name = "beta"
            [profiles.options]
            debug = false
            retries = 3
            """.trimIndent() + "\n"
        config.writeText(docWithArraySubtables)

        val parsed = SolEmbeddedAgentRuntime.DesktopLocaleToml.parse(docWithArraySubtables)
        assertTrue("Two [[profiles]] each with [profiles.options] must parse cleanly", parsed.valid)
        assertFalse("Scoped profiles#0.options and profiles#1.options must NOT collide", parsed.hasDuplicates)

        assertTrue(SolEmbeddedAgentRuntime.writeWebDesktopLocaleOverride(codex, "ja-JP"))
        assertEquals("ja-JP", SolEmbeddedAgentRuntime.readWebDesktopLocaleOverride(codex))
        val written = config.readText()
        assertTrue("First profile subtable must remain intact", "name = \"alpha\"" in written && "debug = true" in written)
        assertTrue("Second profile subtable must remain intact", "name = \"beta\"" in written && "debug = false" in written)

        assertTrue(SolEmbeddedAgentRuntime.writeWebDesktopLocaleOverride(codex, null))
        assertNull(SolEmbeddedAgentRuntime.readWebDesktopLocaleOverride(codex))

        // Duplicate [profiles.options] within the SAME [[profiles]] element must still be flagged as duplicate
        val duplicateInSameElem =
            """
            [[profiles]]
            name = "alpha"
            [profiles.options]
            debug = true
            [profiles.options]
            retries = 2
            """.trimIndent() + "\n"
        val parsedDup = SolEmbeddedAgentRuntime.DesktopLocaleToml.parse(duplicateInSameElem)
        assertTrue(parsedDup.valid)
        assertTrue("Duplicate [profiles.options] in same array element must be flagged", parsedDup.hasDuplicates)
    }

    @Test fun readWebDesktopLocaleOverrideResultDistinguishesAutoExplicitAndUnavailable() {
        val codex = File(SolEmbeddedAgentRuntime.webHome(temp.root, "owner-read-result"), ".codex")
        val config = File(codex, "config.toml")
        if (config.exists()) assertTrue(config.delete())

        val missing = SolEmbeddedAgentRuntime.readWebDesktopLocaleOverrideResult(codex)
        assertEquals(SolEmbeddedAgentRuntime.DesktopLocaleReadStatus.AUTO, missing.status)
        assertNull(missing.override)

        config.writeText("[desktop]\nlocaleOverride = \"pt-PT\"\n")
        val explicit = SolEmbeddedAgentRuntime.readWebDesktopLocaleOverrideResult(codex)
        assertEquals(SolEmbeddedAgentRuntime.DesktopLocaleReadStatus.EXPLICIT, explicit.status)
        assertEquals("pt-PT", explicit.override)

        config.writeText("[desktop\nbroken = \"unterminated\n")
        val corrupt = SolEmbeddedAgentRuntime.readWebDesktopLocaleOverrideResult(codex)
        assertEquals(SolEmbeddedAgentRuntime.DesktopLocaleReadStatus.UNAVAILABLE, corrupt.status)
        assertNull(corrupt.override)

        // R3-P2-04: non-string TOML values and duplicated localeOverride MUST return UNAVAILABLE, never AUTO.
        for (malformedToml in listOf(
            "[desktop]\nlocaleOverride = true\n",
            "[desktop]\nlocaleOverride = 123\n",
            "[desktop]\nlocaleOverride = [\"ja\"]\n",
            "[desktop]\nlocaleOverride = { tag = \"ja-JP\" }\n",
            "desktop = { localeOverride = true }\n",
            "[desktop]\nlocaleOverride = \"ja-JP\"\nlocaleOverride = \"en-US\"\n",
            "[desktop.localeOverride]\ntag = \"ja-JP\"\n",
        )) {
            config.writeText(malformedToml)
            val result = SolEmbeddedAgentRuntime.readWebDesktopLocaleOverrideResult(codex)
            assertEquals(
                "Malformed localeOverride must be UNAVAILABLE: $malformedToml",
                SolEmbeddedAgentRuntime.DesktopLocaleReadStatus.UNAVAILABLE,
                result.status,
            )
            assertNull(malformedToml, result.override)
        }
    }

    @Test fun activePromptPresetChangesWebRouteFingerprintAcrossActivateEditAndDisable() {
        val route = SolMeshClient.PrimaryRouteSnapshot("https://example.invalid/v1", "k1", "deepseek-flash", "openai")
        val disabled = SolEmbeddedAgentRuntime.webRouteFingerprint("user", route, "high", "p1", "cat1")
        val blankPrompt = SolEmbeddedAgentRuntime.webRouteFingerprint("user", route, "high", "p1", "cat1", "   \n  ")
        val activated = SolEmbeddedAgentRuntime.webRouteFingerprint("user", route, "high", "p1", "cat1", "Always answer in concise diffs.")
        val sameTrimmed = SolEmbeddedAgentRuntime.webRouteFingerprint("user", route, "high", "p1", "cat1", "  Always answer in concise diffs.  ")
        val modified = SolEmbeddedAgentRuntime.webRouteFingerprint("user", route, "high", "p1", "cat1", "Always answer with detailed proofs.")
        val disabledAgain = SolEmbeddedAgentRuntime.webRouteFingerprint("user", route, "high", "p1", "cat1", "")

        assertArrayEquals(disabled, blankPrompt)
        assertArrayEquals(activated, sameTrimmed)
        assertFalse("Activating prompt preset must change route fingerprint", disabled.contentEquals(activated))
        assertFalse("Modifying prompt preset must change route fingerprint", activated.contentEquals(modified))
        assertFalse("Disabling prompt preset must differ from active fingerprint", modified.contentEquals(disabledAgain))
        assertArrayEquals("Disabling prompt preset restores base fingerprint", disabled, disabledAgain)
    }

    @Test fun webFetchToolResultReturnsAccurateOkStatusAndEscalationHint() {
        val failed = SolEmbeddedAgentRuntime.formatWebFetchToolResult(
            requestedUrl = "https://example.com/flights",
            fetchRes = ai.sol.next.superapp.SolSearchEngine.FetchResponse(
                ok = false,
                url = "https://example.com/flights",
                error = "Direct HTTP 403",
            ),
        )
        assertFalse("Failed blank web fetch must return ok=false", failed.first)
        assertTrue(failed.second.contains("Direct HTTP 403"))
        assertTrue(failed.second.contains("页面内容无法读取"))

        val clean = SolEmbeddedAgentRuntime.formatWebFetchToolResult(
            requestedUrl = "https://example.com/article",
            fetchRes = ai.sol.next.superapp.SolSearchEngine.FetchResponse(
                ok = true,
                url = "https://example.com/article",
                title = "Clean Article",
                content = "Detailed technical content ".repeat(1_000),
                providerName = "Direct HTTP",
            ),
        )
        assertTrue(clean.first)
        assertTrue(clean.second.contains("【Clean Article】"))
        assertTrue(clean.second.contains("URL: https://example.com/article | 来源: Direct HTTP"))
        assertFalse(clean.second.contains("页面内容无法读取"))
        assertTrue("Content must be bounded to 18,000 chars plus compact header", clean.second.length < 18_300)

        val antiBot = SolEmbeddedAgentRuntime.formatWebFetchToolResult(
            requestedUrl = "https://example.com/protected",
            fetchRes = ai.sol.next.superapp.SolSearchEngine.FetchResponse(
                ok = true,
                url = "https://example.com/protected",
                title = "Just a moment...",
                content = "Just a moment... Checking your browser before accessing.",
                providerName = "Direct HTTP",
            ),
        )
        assertTrue(antiBot.first)
        assertTrue(antiBot.second.contains("页面内容无法读取"))
    }

    @Test fun webSearchToolResultReturnsAccurateOkStatusForFailureEmptyHitsAndSuccess() {
        val failed = SolEmbeddedAgentRuntime.formatWebSearchToolResult(
            ai.sol.next.superapp.SolSearchEngine.SearchResponse(
                ok = false,
                query = "shenzhen flights",
                providerName = "DeepSeek Search",
                elapsedMs = 42L,
                hits = emptyList(),
                error = "Upstream HTTP 503",
            ),
        )
        assertFalse("Failed web search must return ok=false", failed.first)
        assertTrue(failed.second.contains("shenzhen flights"))
        assertTrue(failed.second.contains("Upstream HTTP 503"))
        assertTrue(failed.second.contains("本次搜索没有可用结果"))

        val emptyHits = SolEmbeddedAgentRuntime.formatWebSearchToolResult(
            ai.sol.next.superapp.SolSearchEngine.SearchResponse(
                ok = true,
                query = "extremely-rare-query-xyz",
                providerName = "Sol Built-in",
                elapsedMs = 18L,
                hits = emptyList(),
                error = "",
            ),
        )
        assertFalse("Empty-hits web search must return ok=false", emptyHits.first)
        assertTrue(emptyHits.second.contains("extremely-rare-query-xyz"))
        assertTrue(emptyHits.second.contains("本次搜索没有可用结果"))

        val failedEvenWithHits = SolEmbeddedAgentRuntime.formatWebSearchToolResult(
            ai.sol.next.superapp.SolSearchEngine.SearchResponse(
                ok = false,
                query = "partial",
                providerName = "Fallback",
                elapsedMs = 10L,
                hits = listOf(
                    ai.sol.next.superapp.SolSearchEngine.SearchHit(
                        title = "Partial Hit",
                        url = "https://example.com/partial",
                        snippet = "snippet",
                    ),
                ),
                error = "Provider error",
            ),
        )
        assertFalse("Search with ok=false must return ok=false even if hits non-empty", failedEvenWithHits.first)

        val success = SolEmbeddedAgentRuntime.formatWebSearchToolResult(
            ai.sol.next.superapp.SolSearchEngine.SearchResponse(
                ok = true,
                query = "kotlin coroutines",
                providerName = "DeepSeek Search",
                elapsedMs = 64L,
                hits = listOf(
                    ai.sol.next.superapp.SolSearchEngine.SearchHit(
                        title = "Kotlin Coroutines Guide",
                        url = "https://kotlinlang.org/docs/coroutines-guide.html",
                        snippet = "Official guide to structured concurrency in Kotlin.",
                        source = "DeepSeek Search",
                    ),
                ),
            ),
        )
        assertTrue("Successful non-empty web search must return ok=true", success.first)
        assertTrue(success.second.contains("DeepSeek Search"))
        assertTrue(success.second.contains("查询时间"))
        assertTrue(success.second.contains("1. Kotlin Coroutines Guide"))
        assertTrue(success.second.contains("Official guide to structured concurrency in Kotlin."))
        assertTrue(success.second.contains("https://kotlinlang.org/docs/coroutines-guide.html"))
        assertFalse(success.second.contains("TRY ALTERNATE QUERIES OR BROWSER / VIRTUAL SCREEN"))
    }

    @Test fun webOverridesAndDeveloperInstructionsApplyActivePromptPresetOnlyWhenNonBlank() {
        val cwd = temp.newFolder("workspace-prompts").canonicalFile
        val baseWeb = SolEmbeddedAgentRuntime.webOverrides("deepseek-flash", "medium", 34567, cwd, activePromptPreset = null)
        val blankWeb = SolEmbeddedAgentRuntime.webOverrides("deepseek-flash", "medium", 34567, cwd, activePromptPreset = "   ")
        val activeWeb = SolEmbeddedAgentRuntime.webOverrides("deepseek-flash", "medium", 34567, cwd, activePromptPreset = "Always respond with concise diffs.")
        assertEquals(baseWeb, blankWeb)
        assertFalse(baseWeb.single { it.startsWith("developer_instructions=") }.contains("User active prompt instructions"))
        assertTrue(activeWeb.single { it.startsWith("developer_instructions=") }.contains("Always respond with concise diffs."))

        val baseDev = SolEmbeddedAgentRuntime.buildDeveloperInstructions("", "", "", activePromptPreset = null)
        val blankDev = SolEmbeddedAgentRuntime.buildDeveloperInstructions("", "", "", activePromptPreset = "")
        val activeDev = SolEmbeddedAgentRuntime.buildDeveloperInstructions("", "", "", activePromptPreset = "Prefer Kotlin unit tests.")
        assertEquals(baseDev, blankDev)
        assertFalse(baseDev.contains("User active prompt instructions"))
        assertTrue(activeDev.contains("Prefer Kotlin unit tests."))
    }

    @Test fun concurrentRapidLocalePickerWritesGuaranteeLatestSelectionWins() = runBlocking {
        val cwd = temp.newFolder("workspace-concurrent").canonicalFile
        val codex = File(SolEmbeddedAgentRuntime.webHome(temp.root, "owner-concurrent"), ".codex")
        SolEmbeddedAgentRuntime.configureWebDesktop(codex, cwd)

        // Synchronously allocate monotonic revisions in picker tap order: ja-JP -> fr-FR -> ko-KR.
        val r1 = SolEmbeddedAgentRuntime.allocateLocaleWriteRevision(codex)
        val r2 = SolEmbeddedAgentRuntime.allocateLocaleWriteRevision(codex)
        val r3 = SolEmbeddedAgentRuntime.allocateLocaleWriteRevision(codex)
        assertTrue(r1 < r2 && r2 < r3)

        // Start out of order and delay the earliest write so it arrives AFTER the newest write.
        val results = listOf(
            async(Dispatchers.IO) {
                delay(40L)
                SolEmbeddedAgentRuntime.writeWebDesktopLocaleOverrideSerialized(codex, "ja-JP", r1)
            },
            async(Dispatchers.IO) {
                delay(15L)
                SolEmbeddedAgentRuntime.writeWebDesktopLocaleOverrideSerialized(codex, "fr-FR", r2)
            },
            async(Dispatchers.IO) {
                SolEmbeddedAgentRuntime.writeWebDesktopLocaleOverrideSerialized(codex, "ko-KR", r3)
            },
        ).awaitAll()

        assertEquals(SolEmbeddedAgentRuntime.LocaleWriteResult.SUPERSEDED, results[0])
        assertEquals(SolEmbeddedAgentRuntime.LocaleWriteResult.SUPERSEDED, results[1])
        assertEquals(SolEmbeddedAgentRuntime.LocaleWriteResult.APPLIED, results[2])
        assertEquals("ko-KR", SolEmbeddedAgentRuntime.readWebDesktopLocaleOverride(codex))
        assertTrue("projectlessWorkspaceRoot = \"$cwd/tasks\"" in File(codex, "config.toml").readText())
    }

    @Test fun accountSwitchIsolationPreventsCrossAccountLocaleWrites() = runBlocking {
        val cwdA = temp.newFolder("ws-acct-a").canonicalFile
        val cwdB = temp.newFolder("ws-acct-b").canonicalFile
        val codexA = File(SolEmbeddedAgentRuntime.webHome(temp.root, "account-a"), ".codex")
        val codexB = File(SolEmbeddedAgentRuntime.webHome(temp.root, "account-b"), ".codex")
        SolEmbeddedAgentRuntime.configureWebDesktop(codexA, cwdA, initialLocaleOverride = "en-US")
        SolEmbeddedAgentRuntime.configureWebDesktop(codexB, cwdB, initialLocaleOverride = "fr-FR")

        // Capture account-a's target directory & revision synchronously before switching active account to account-b.
        @Suppress("UNUSED_VARIABLE")
        var activeUid = "account-a"
        val capturedUid = activeUid
        val capturedCodex = SolEmbeddedAgentRuntime.webCodexDirForUid(temp.root, capturedUid)
        val revA = SolEmbeddedAgentRuntime.allocateLocaleWriteRevision(capturedCodex)

        // Simulate account switch BEFORE the queued IO coroutine executes.
        activeUid = "account-b"
        val writeResult = SolEmbeddedAgentRuntime.writeWebDesktopLocaleOverrideSerialized(capturedCodex, "ja-JP", revA)

        assertEquals(SolEmbeddedAgentRuntime.LocaleWriteResult.APPLIED, writeResult)
        assertEquals("ja-JP", SolEmbeddedAgentRuntime.readWebDesktopLocaleOverride(codexA))
        assertEquals(
            "Queued write for account-a must never mutate account-b's config.toml",
            "fr-FR",
            SolEmbeddedAgentRuntime.readWebDesktopLocaleOverride(codexB),
        )
    }

    @Test fun historicalSeededChineseMigrationPolicyPreservesGenuineChoicesAndAppliesPendingLogin() {
        val cwd = temp.newFolder("ws-migrate").canonicalFile
        val codex = File(SolEmbeddedAgentRuntime.webHome(temp.root, "owner-migrate"), ".codex")
        SolEmbeddedAgentRuntime.configureWebDesktop(codex, cwd, initialLocaleOverride = "zh-CN")

        // 1. Upgrade in Auto mode with legacy seeded zh-CN -> clear stale override.
        val autoUpgrade = SolEmbeddedAgentRuntime.planWebDesktopLocaleMigration(
            alreadyMigrated = false,
            explicitZhChosen = false,
            pendingLoginCode = null,
            androidAppLanguage = "auto",
            existingTomlOverride = SolEmbeddedAgentRuntime.readWebDesktopLocaleOverride(codex),
        )
        assertTrue(autoUpgrade.shouldWrite)
        assertNull(autoUpgrade.targetOverride)
        assertTrue(autoUpgrade.markMigrated)
        assertFalse(autoUpgrade.markExplicitZh)
        assertTrue(SolEmbeddedAgentRuntime.writeWebDesktopLocaleOverride(codex, autoUpgrade.targetOverride))
        assertNull(SolEmbeddedAgentRuntime.readWebDesktopLocaleOverride(codex))
        assertTrue("projectlessWorkspaceRoot = \"$cwd/tasks\"" in File(codex, "config.toml").readText())

        // 2. Post-migration genuine explicit zh-CN choice must be preserved forever.
        assertTrue(SolEmbeddedAgentRuntime.writeWebDesktopLocaleOverride(codex, "zh-CN"))
        val postMigrationZh = SolEmbeddedAgentRuntime.planWebDesktopLocaleMigration(
            alreadyMigrated = true,
            explicitZhChosen = true,
            pendingLoginCode = null,
            androidAppLanguage = "zh-CN",
            existingTomlOverride = SolEmbeddedAgentRuntime.readWebDesktopLocaleOverride(codex),
        )
        assertFalse(postMigrationZh.shouldWrite)
        assertEquals("zh-CN", postMigrationZh.targetOverride)

        // 3. Upgrade where user already had explicit zh-CN in Android settings -> preserve zh-CN.
        val explicitAndroidZh = SolEmbeddedAgentRuntime.planWebDesktopLocaleMigration(
            alreadyMigrated = false,
            explicitZhChosen = false,
            pendingLoginCode = null,
            androidAppLanguage = "zh-CN",
            existingTomlOverride = "zh-CN",
        )
        assertFalse(explicitAndroidZh.shouldWrite)
        assertTrue(explicitAndroidZh.markExplicitZh)
        assertTrue(explicitAndroidZh.markMigrated)

        // 4. Upgrade with non-zh-CN override already in config.toml -> preserve it.
        val existingJapanese = SolEmbeddedAgentRuntime.planWebDesktopLocaleMigration(
            alreadyMigrated = false,
            explicitZhChosen = false,
            pendingLoginCode = null,
            androidAppLanguage = "auto",
            existingTomlOverride = "ja-JP",
        )
        assertFalse(existingJapanese.shouldWrite)
        assertEquals("ja-JP", existingJapanese.targetOverride)
        assertTrue(existingJapanese.markMigrated)

        // 5. Pending login-screen selection (e.g., Japanese picked before uid bound) overrides stale zh-CN.
        val pendingJapanese = SolEmbeddedAgentRuntime.planWebDesktopLocaleMigration(
            alreadyMigrated = false,
            explicitZhChosen = false,
            pendingLoginCode = "ja",
            androidAppLanguage = "ja",
            existingTomlOverride = "zh-CN",
        )
        assertTrue(pendingJapanese.shouldWrite)
        assertEquals("ja-JP", pendingJapanese.targetOverride)
        assertTrue(pendingJapanese.clearPendingLogin)
        assertTrue(pendingJapanese.markMigrated)

        // 6. Pending login-screen Auto selection clears stale zh-CN.
        val pendingAuto = SolEmbeddedAgentRuntime.planWebDesktopLocaleMigration(
            alreadyMigrated = true,
            explicitZhChosen = true,
            pendingLoginCode = "auto",
            androidAppLanguage = "auto",
            existingTomlOverride = "zh-CN",
        )
        assertTrue(pendingAuto.shouldWrite)
        assertNull(pendingAuto.targetOverride)
        assertTrue(pendingAuto.clearPendingLogin)
    }

    @Test fun systemLocaleSnapshotResolvesFirstSupportedEffectiveLocaleAndRetainsOrderedList() {
        val snapshot = SolEmbeddedAgentRuntime.resolveSystemLocaleSnapshot(
            listOf(Locale.forLanguageTag("eo-001"), Locale.forLanguageTag("ja-JP")),
        )
        assertEquals("ja-JP", snapshot.effectiveLocale)
        assertEquals(listOf("eo-001", "ja-JP"), snapshot.preferredLanguages)

        val fallback = SolEmbeddedAgentRuntime.resolveSystemLocaleSnapshot(
            listOf(Locale.forLanguageTag("eo-001")),
        )
        assertEquals("en-US", fallback.effectiveLocale)
        assertEquals(listOf("eo-001"), fallback.preferredLanguages)
    }

    @Test fun localCatalogIsDiscoverableWithoutAutomaticallyInstallingPlugins() {
        val cwd = temp.newFolder("project")
        val marketplace = temp.newFolder("marketplace")
        val args = SolEmbeddedAgentRuntime.webOverrides("test", "high", 34567, cwd, marketplace)
        assertTrue("marketplaces.sol-personal.source_type=\"local\"" in args)
        assertTrue("marketplaces.sol-personal.source=\"$marketplace\"" in args)
        assertTrue("marketplaces.sol-personal.auto_update=false" in args)
        assertFalse(args.any { it.startsWith("plugins.") || it == "add" || it == "login" })
        val catalog = File(marketplace, ".agents/plugins/marketplace.json")
        catalog.parentFile!!.mkdirs()
        catalog.writeText("""{"name":"sol-personal","plugins":[]}""")
        assertTrue(runCatching { SolWebSkills.marketplace(temp.root) }.isFailure)
    }

    @Test fun closeReleasesOnlyThisSessionAndLateRegistrationsRunImmediately() {
        var released = 0
        var killed = 0
        val session = SolEmbeddedAgentRuntime.WebSession(
            mapOf("SOL_RT_PROXY_TOKEN" to "ephemeral-test-value"), emptyList(), "test", temp.root,
        ) { released++ }
        assertFalse(session.toString().contains("ephemeral-test-value"))
        session.onClose { throw IllegalStateException("one optional handler failed") }
        session.onClose { killed++ }
        session.close()
        session.close()
        assertEquals(1, released)
        assertEquals(1, killed)
        session.onClose { killed++ }
        assertEquals(2, killed)
    }

    @Test fun nextFallbackChatEffortStepsDownCleanlyAcrossAllReasoningLevels() {
        for (upper in listOf("xhigh", "max", "ultra", "persistent", " XHIGH ", "Max")) {
            assertEquals("high", SolEmbeddedAgentRuntime.nextFallbackChatEffort(upper))
        }
        assertEquals("low", SolEmbeddedAgentRuntime.nextFallbackChatEffort("minimal"))
        assertEquals("low", SolEmbeddedAgentRuntime.nextFallbackChatEffort(" MINIMAL "))
        for (terminal in listOf("low", "medium", "high", "none", "off", "", "unknown")) {
            assertNull(terminal, SolEmbeddedAgentRuntime.nextFallbackChatEffort(terminal))
        }
    }

    @Test fun downgradeNativeReasoningPayloadStepsDownAndStripsWithoutMutatingOtherFields() {
        val xhighPayload = buildJsonObject {
            put("model", "gpt-5.4")
            put("input", "check flights")
            put("reasoning", buildJsonObject {
                put("effort", "xhigh")
                put("summary", "auto")
            })
        }
        val stepped = SolEmbeddedAgentRuntime.downgradeNativeReasoningPayload(xhighPayload)
        assertNotNull(stepped)
        assertEquals("gpt-5.4", stepped!!["model"]?.jsonPrimitive?.content)
        assertEquals("check flights", stepped["input"]?.jsonPrimitive?.content)
        assertEquals("high", stepped["reasoning"]?.jsonObject?.get("effort")?.jsonPrimitive?.content)
        assertEquals("auto", stepped["reasoning"]?.jsonObject?.get("summary")?.jsonPrimitive?.content)

        val stripped = SolEmbeddedAgentRuntime.downgradeNativeReasoningPayload(stepped)
        assertNotNull(stripped)
        assertFalse("reasoning" in stripped!!)
        assertEquals("gpt-5.4", stripped["model"]?.jsonPrimitive?.content)
        assertNull(SolEmbeddedAgentRuntime.downgradeNativeReasoningPayload(stripped))

        for (upper in listOf("max", "ultra", "persistent")) {
            val payload = buildJsonObject {
                put("model", "relay-model")
                put("reasoning", buildJsonObject { put("effort", upper) })
            }
            val next = SolEmbeddedAgentRuntime.downgradeNativeReasoningPayload(payload)
            assertEquals("high", next?.get("reasoning")?.jsonObject?.get("effort")?.jsonPrimitive?.content)
        }

        val minimalPayload = buildJsonObject {
            put("model", "relay-model")
            put("reasoning", buildJsonObject { put("effort", "minimal") })
        }
        val minimalNext = SolEmbeddedAgentRuntime.downgradeNativeReasoningPayload(minimalPayload)
        assertEquals("low", minimalNext?.get("reasoning")?.jsonObject?.get("effort")?.jsonPrimitive?.content)
        val minimalStripped = SolEmbeddedAgentRuntime.downgradeNativeReasoningPayload(minimalNext!!)
        assertNotNull(minimalStripped)
        assertFalse("reasoning" in minimalStripped!!)

        for (directDrop in listOf("none", "low", "medium", "high")) {
            val payload = buildJsonObject {
                put("model", "relay-model")
                put("reasoning", buildJsonObject { put("effort", directDrop) })
            }
            val dropped = SolEmbeddedAgentRuntime.downgradeNativeReasoningPayload(payload)
            assertNotNull(dropped)
            assertFalse("reasoning" in dropped!!)
        }
    }

    @Test fun rejectedLevelCannotFallBackToAnUnlistedLevelInEitherProtocol() {
        val route = SolMeshClient.PrimaryRouteSnapshot("https://relay.invalid/v1", "fixture", "relay", "openai_responses")
        val session = SolEmbeddedAgentRuntime.ResponsesSession(route)
        val metadata = ai.sol.next.core.net.SolProviderGateway.ModelMetadata("relay", reasoningEfforts = listOf("max", "medium"))
        val req = buildJsonObject {
            put("input", "hello")
            put("reasoning", buildJsonObject { put("effort", "max") })
        }
        val seen = mutableListOf<String?>()
        repeat(2) {
            assertTrue(session.forward(req, route, ByteArrayOutputStream(), true, metadata) { request ->
                val body = okio.Buffer().also { request.body!!.writeTo(it) }.readUtf8()
                val effort = Json.parseToJsonElement(body).jsonObject["reasoning"]?.jsonObject?.get("effort")?.jsonPrimitive?.content
                seen += effort
                val error = effort == "max"
                val reply = if (error) """{"error":{"message":"Unsupported value 'max' for reasoning.effort"}}"""
                    else "data: {\"type\":\"response.completed\"}\n\n"
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                    .code(if (error) 400 else 200).message("fixture")
                    .header("Content-Type", if (error) "application/json" else "text/event-stream")
                    .body(reply.toResponseBody()).build()
            })
        }
        assertEquals(listOf("max", null, null), seen)
        assertEquals(SolEmbeddedAgentRuntime.ChatEffortDecision.Omit,
            session.handleChatEffortRejection(route, "max", "Unsupported value 'max'", metadata.supportedLevels))
        assertEquals(SolEmbeddedAgentRuntime.ChatEffortDecision.Omit,
            session.resolveChatEffortDecision(route, "max", metadata.supportedLevels))
    }

    @Test fun nativeResponsesForwardAutoDowngradesRejectedReasoningEffortBeforeStreaming() {
        val route = SolMeshClient.PrimaryRouteSnapshot(
            baseUrl = "https://relay.invalid/v1",
            apiKey = "test-key",
            model = "gpt-5.4",
            protocol = "openai_responses",
        )
        val session = SolEmbeddedAgentRuntime.ResponsesSession(route)
        val req = buildJsonObject {
            put("model", "gpt-5.4")
            put("input", "hello")
            put("reasoning", buildJsonObject { put("effort", "xhigh") })
        }
        val seenEfforts = mutableListOf<String?>()
        val out = ByteArrayOutputStream()
        val okSse = "data: {\"type\":\"response.completed\"}\n\n"
        assertTrue(session.forward(req, route, out, supportsReasoning = true) { request ->
            val posted = okio.Buffer().also { request.body!!.writeTo(it) }.readUtf8()
            val parsed = Json.parseToJsonElement(posted).jsonObject
            val effort = parsed["reasoning"]?.jsonObject?.get("effort")?.jsonPrimitive?.content
            seenEfforts += effort
            val (code, body) = if (effort == "xhigh") {
                400 to """{"error":{"message":"Unsupported value 'xhigh' for reasoning.effort"}}"""
            } else {
                200 to okSse
            }
            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message(if (code == 200) "OK" else "Bad Request")
                .header("Content-Type", if (code == 200) "text/event-stream; charset=utf-8" else "application/json")
                .body(body.toResponseBody())
                .build()
        })
        assertEquals(listOf("xhigh", "high"), seenEfforts)
        assertTrue(out.toString("UTF-8").startsWith("HTTP/1.1 200 OK"))
        assertEquals(okSse, out.toString("UTF-8").substringAfter("\r\n\r\n"))

        // Second turn in same session remembers xhigh was rejected and sends high immediately.
        val out2 = ByteArrayOutputStream()
        val seenSecond = mutableListOf<String?>()
        assertTrue(session.forward(req, route, out2, supportsReasoning = true) { request ->
            val posted = okio.Buffer().also { request.body!!.writeTo(it) }.readUtf8()
            val parsed = Json.parseToJsonElement(posted).jsonObject
            seenSecond += parsed["reasoning"]?.jsonObject?.get("effort")?.jsonPrimitive?.content
            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .header("Content-Type", "text/event-stream; charset=utf-8")
                .body(okSse.toResponseBody())
                .build()
        })
        assertEquals(listOf("high"), seenSecond)
    }

    @Test fun rejectingChatHighEffortDoesNotSuppressSubsequentMediumAndPreservesCachedOmission() {
        val route = SolMeshClient.PrimaryRouteSnapshot(
            baseUrl = "https://relay.invalid/v1",
            apiKey = "test-key",
            model = "custom-chat-model",
            protocol = "openai",
        )
        val session = SolEmbeddedAgentRuntime.ResponsesSession(route)
        assertEquals(
            SolEmbeddedAgentRuntime.ChatEffortDecision.Use("high"),
            session.resolveChatEffortDecision(route, "high"),
        )

        // Upstream rejects 'high' as an invalid value — NOT the reasoning_effort parameter itself.
        val afterHighRejected = session.handleChatEffortRejection(
            route,
            "high",
            """{"error":{"message":"invalid value 'high' for reasoning_effort"}}""",
        )
        assertEquals(SolEmbeddedAgentRuntime.ChatEffortDecision.Omit, afterHighRejected)
        assertTrue("Parameter itself must stay enabled after value-only 'high' rejection", session.supportsChatEffort(route))

        // Cached omission for 'high' is preserved cleanly (never falls back to 'high').
        assertEquals(
            SolEmbeddedAgentRuntime.ChatEffortDecision.Omit,
            session.resolveChatEffortDecision(route, "high"),
        )

        // Subsequent 'medium' request MUST still send reasoning_effort = 'medium'.
        assertEquals(
            SolEmbeddedAgentRuntime.ChatEffortDecision.Use("medium"),
            session.resolveChatEffortDecision(route, "medium"),
        )

        // Explicit parameter-unsupported error disables the entire parameter on a separate route.
        val unsupportedRoute = route.copy(model = "legacy-chat-model")
        val afterParamRejected = session.handleChatEffortRejection(
            unsupportedRoute,
            "high",
            """{"error":{"message":"Unknown parameter: 'reasoning_effort'"}}""",
        )
        assertEquals(SolEmbeddedAgentRuntime.ChatEffortDecision.Omit, afterParamRejected)
        assertFalse(session.supportsChatEffort(unsupportedRoute))
        assertEquals(
            SolEmbeddedAgentRuntime.ChatEffortDecision.Omit,
            session.resolveChatEffortDecision(unsupportedRoute, "medium"),
        )
    }

    @Test fun nativeResponsesSummaryErrorStripsOnlySummaryWhilePreservingEffortAndPreservesCachedOmission() {
        val route = SolMeshClient.PrimaryRouteSnapshot(
            baseUrl = "https://relay.invalid/v1",
            apiKey = "test-key",
            model = "gpt-5.4",
            protocol = "openai_responses",
        )
        val session = SolEmbeddedAgentRuntime.ResponsesSession(route)
        val okSse = "data: {\"type\":\"response.completed\"}\n\n"

        // 1. Error mentioning reasoning.summary must strip ONLY summary while preserving effort='high'.
        val summaryReq = buildJsonObject {
            put("model", "gpt-5.4")
            put("input", "hello")
            put("reasoning", buildJsonObject {
                put("effort", "high")
                put("summary", "auto")
            })
        }
        val seenTurn1 = mutableListOf<Pair<String?, String?>>()
        val out1 = ByteArrayOutputStream()
        assertTrue(session.forward(summaryReq, route, out1, supportsReasoning = true) { request ->
            val posted = okio.Buffer().also { request.body!!.writeTo(it) }.readUtf8()
            val reasoning = Json.parseToJsonElement(posted).jsonObject["reasoning"]?.jsonObject
            val effort = reasoning?.get("effort")?.jsonPrimitive?.content
            val summary = reasoning?.get("summary")?.jsonPrimitive?.content
            seenTurn1 += effort to summary
            val (code, body) = if (summary != null) {
                400 to """{"error":{"message":"Unsupported parameter: 'reasoning.summary' is not enabled for this organization"}}"""
            } else {
                200 to okSse
            }
            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message(if (code == 200) "OK" else "Bad Request")
                .header("Content-Type", if (code == 200) "text/event-stream; charset=utf-8" else "application/json")
                .body(body.toResponseBody())
                .build()
        })
        assertEquals(listOf("high" to "auto", "high" to null), seenTurn1)

        // Next turn remembers summary is unsupported and keeps effort='high' directly.
        val decisionTurn2 = session.resolveNativeReasoningDecision(route, summaryReq)
        assertTrue(decisionTurn2 is SolEmbeddedAgentRuntime.NativeReasoningDecision.Use)
        val turn2Reasoning = (decisionTurn2 as SolEmbeddedAgentRuntime.NativeReasoningDecision.Use).payload["reasoning"]?.jsonObject
        assertEquals("high", turn2Reasoning?.get("effort")?.jsonPrimitive?.content)
        assertFalse("summary" in turn2Reasoning!!)

        // 2. Rejecting 'high' value caches Omit for 'high' without suppressing subsequent 'medium'.
        val highOnlyReq = buildJsonObject {
            put("model", "gpt-5.4")
            put("input", "hello")
            put("reasoning", buildJsonObject { put("effort", "high") })
        }
        val out2 = ByteArrayOutputStream()
        val seenHighRetry = mutableListOf<String?>()
        assertTrue(session.forward(highOnlyReq, route, out2, supportsReasoning = true) { request ->
            val posted = okio.Buffer().also { request.body!!.writeTo(it) }.readUtf8()
            val effort = Json.parseToJsonElement(posted).jsonObject["reasoning"]?.jsonObject?.get("effort")?.jsonPrimitive?.content
            seenHighRetry += effort
            val (code, body) = if (effort == "high") {
                400 to """{"error":{"message":"invalid value 'high' for reasoning.effort"}}"""
            } else {
                200 to okSse
            }
            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message(if (code == 200) "OK" else "Bad Request")
                .header("Content-Type", if (code == 200) "text/event-stream; charset=utf-8" else "application/json")
                .body(body.toResponseBody())
                .build()
        })
        assertEquals(listOf("high", null), seenHighRetry)

        // Cached omission for 'high' stays Omit and prepareNativePayload strips reasoning completely.
        assertEquals(
            SolEmbeddedAgentRuntime.NativeReasoningDecision.Omit,
            session.resolveNativeReasoningDecision(route, highOnlyReq),
        )
        assertFalse("reasoning" in session.prepareNativePayload(route, highOnlyReq))

        // Subsequent 'medium' request still uses reasoning.effort = 'medium'.
        val mediumReq = buildJsonObject {
            put("model", "gpt-5.4")
            put("input", "hello")
            put("reasoning", buildJsonObject { put("effort", "medium") })
        }
        val mediumDecision = session.resolveNativeReasoningDecision(route, mediumReq)
        assertTrue(mediumDecision is SolEmbeddedAgentRuntime.NativeReasoningDecision.Use)
        assertEquals(
            "medium",
            (mediumDecision as SolEmbeddedAgentRuntime.NativeReasoningDecision.Use)
                .payload["reasoning"]?.jsonObject?.get("effort")?.jsonPrimitive?.content,
        )
    }

    @Test fun localRuntimeTomlPreservesAllWireReasoningEffortLevelsCleanly() {
        val cwd = temp.newFolder("ws-effort").canonicalFile.absolutePath
        for (level in listOf("none", "minimal", "low", "medium", "high", "xhigh")) {
            val webToml = SolEmbeddedAgentRuntime.buildLocalRuntimeToml(
                "m", level, 34567, "", "test", webWorkspace = cwd,
            )
            assertTrue("web $level", "model_reasoning_effort = \"$level\"" in webToml)
            val cliToml = SolEmbeddedAgentRuntime.buildLocalRuntimeToml(
                "m", level, 34567, "", "test", webWorkspace = null,
            )
            assertTrue("cli $level", "model_reasoning_effort = \"$level\"" in cliToml)
        }
        for (extended in listOf("max", "ultra", "persistent")) {
            val webToml = SolEmbeddedAgentRuntime.buildLocalRuntimeToml(
                "m", extended, 34567, "", "test", webWorkspace = cwd,
            )
            assertTrue("web $extended", "model_reasoning_effort = \"$extended\"" in webToml)
            val cliToml = SolEmbeddedAgentRuntime.buildLocalRuntimeToml(
                "m", extended, 34567, "", "test", webWorkspace = null,
            )
            assertTrue("cli $extended -> xhigh", "model_reasoning_effort = \"xhigh\"" in cliToml)
        }
    }

    @Test fun webSearchSchemaAndDeveloperInstructionsExposeBoundedLivePriceComparison() {
        val searchTool = SolEmbeddedAgentRuntime.buildMcpToolsList()
            .mapNotNull { it as? kotlinx.serialization.json.JsonObject }
            .single { it["name"]?.jsonPrimitive?.content == "sol_web_search" }
        val maxResultsDesc = searchTool["inputSchema"]?.jsonObject
            ?.get("properties")?.jsonObject
            ?.get("max_results")?.jsonObject
            ?.get("description")?.jsonPrimitive?.content.orEmpty()
        assertTrue(maxResultsDesc, "1-12" in maxResultsDesc && "default 8" in maxResultsDesc)

        val cwd = temp.newFolder("ws-lookup").canonicalFile
        val webInstr = SolEmbeddedAgentRuntime.webOverrides("deepseek-flash", "high", 34567, cwd)
            .chunked(2).map { it[1] }.single { it.startsWith("developer_instructions=") }
        val cliInstr = SolEmbeddedAgentRuntime.buildDeveloperInstructions("", "", "")
        for (instr in listOf(webInstr, cliInstr)) {
            assertTrue("REAL-TIME PRICE LOOKUP" in instr)
            assertTrue("never repeat an equivalent query" in instr)
            assertTrue("Compare up to three OTA channels" in instr)
            assertTrue("dated observations" in instr)
            assertTrue("sol_vscreen_skydive" in instr)
            assertTrue("sol_os_action(op='open_url' / 'browser_task')" in instr)
            assertTrue("bypass captcha" in instr.lowercase(Locale.ROOT))
        }
        assertTrue("sol_web_search" in cliInstr)
    }
}
