// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import java.io.File
import java.nio.file.Files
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

    @Test fun desktopDefaultsStayPersonalAndDoNotOverwriteUserPreferences() {
        val cwd = temp.newFolder("workspace").canonicalFile
        val codex = File(SolEmbeddedAgentRuntime.webHome(temp.root, "owner"), ".codex")
        SolEmbeddedAgentRuntime.configureWebDesktop(codex, cwd)
        val config = File(codex, "config.toml")
        val text = config.readText()
        assertTrue(File(cwd, "tasks").isDirectory)
        assertTrue("localeOverride = \"zh-CN\"" in text)
        assertTrue("projectlessWorkspaceRoot = \"$cwd/tasks\"" in text)
        assertFalse("api_key" in text || "model_provider" in text || "mcp_servers" in text)
        config.writeText("custom")
        SolEmbeddedAgentRuntime.configureWebDesktop(codex, cwd)
        assertEquals("custom", config.readText())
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
}
