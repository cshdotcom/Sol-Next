/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.bridge

import ai.sol.next.core.net.SolProviderGateway
import ai.sol.next.os.SolPermissionBootstrap
import ai.sol.next.os.SolRomAdapter
import ai.sol.next.settings.SolSettingsStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class SolArchitectureAndPolicyUpgradeTest {

    @Test
    fun manifestAndDeviceAdminPolicyDeclareSafeSystemManagementPermissions() {
        val manifest = File("src/main/AndroidManifest.xml").readText(Charsets.UTF_8)
        assertTrue(manifest.contains("android.permission.MANAGE_EXTERNAL_STORAGE"))
        assertTrue(manifest.contains("android.permission.WRITE_SETTINGS"))
        assertTrue(manifest.contains("android.permission.PACKAGE_USAGE_STATS"))
        assertTrue(manifest.contains("android.permission.ACCESS_NOTIFICATION_POLICY"))
        assertTrue(manifest.contains("android.permission.WRITE_SECURE_SETTINGS"))
        assertTrue(manifest.contains("android.permission.READ_MEDIA_IMAGES"))
        assertTrue(manifest.contains(".os.SolDeviceAdminReceiver"))

        val policyXml = File("src/main/res/xml/sol_device_admin_policies.xml").readText(Charsets.UTF_8)
        assertTrue(policyXml.contains("<force-lock"))
        assertFalse("Device admin must NEVER declare destructive wipe-data policy", policyXml.contains("wipe-data"))
        assertFalse("Device admin must NEVER declare reset-password policy", policyXml.contains("reset-password"))
    }

    @Test
    fun oneTapPermissionCascadeAndShellPermissionConfigCoverAllAdminCapabilities() {
        val missing = listOf("a11y", "all_files", "device_admin", "write_settings")
        assertEquals("a11y", SolPermissionBootstrap.nextOneTapCascadeStep(missing, emptySet()))
        assertEquals("all_files", SolPermissionBootstrap.nextOneTapCascadeStep(missing, setOf("a11y")))
        assertEquals("device_admin", SolPermissionBootstrap.nextOneTapCascadeStep(missing, setOf("a11y", "all_files")))
        assertNull(SolPermissionBootstrap.nextOneTapCascadeStep(missing, missing.toSet()))

        val shellPerms = SolPermissionBootstrap.fullShellGrantableRuntimePermissions(sdkInt = 36)
        assertTrue(shellPerms.contains("android.permission.RECORD_AUDIO"))
        assertTrue(shellPerms.contains("android.permission.WRITE_SECURE_SETTINGS"))
        assertTrue(shellPerms.contains("android.permission.READ_MEDIA_IMAGES"))

        // The legacy command generator must remain correct even in a test run of the public mobile APK.
        val legacy = "ai.sol.next.coretest"
        val fakeCtx = object : android.content.ContextWrapper(null) {
            override fun getPackageName(): String = legacy
        }
        val commands = mutableListOf<String>()
        val summary = SolRomAdapter.applyShellPermissionFixes(fakeCtx) { cmd ->
            commands += cmd
            if (cmd.startsWith("settings get secure enabled_accessibility_services")) {
                0 to "com.other.svc/.A11y"
            } else {
                0 to "ok"
            }
        }
        assertTrue(summary.contains("系统管理权限"))
        assertTrue(commands.any { it.contains("pm grant $legacy android.permission.WRITE_SECURE_SETTINGS") })
        assertTrue(commands.any { it.contains("MANAGE_EXTERNAL_STORAGE allow") })
        assertTrue(commands.any { it.contains("WRITE_SETTINGS allow") })
        assertTrue(commands.any { it.contains("GET_USAGE_STATS allow") })
        assertTrue(commands.any { it.contains("REQUEST_INSTALL_PACKAGES allow") })
        assertTrue(commands.any { it.contains("cmd notification allow_dnd $legacy") })
        assertTrue(commands.any { it.contains("com.other.svc/.A11y:$legacy/ai.sol.next.os.SolOsAccessibilityService") })
    }

    @Test
    fun mobileUpdatesNeverAutomaticallyApplyLegacyShellGrants() {
        val mobilePackage = if (ai.sol.next.BuildConfig.SOL_CODEX_MOBILE)
            ai.sol.next.BuildConfig.APPLICATION_ID else "ai.sol.next.aurora"
        val phone = object : android.content.ContextWrapper(null) {
            override fun getPackageName() = mobilePackage
        }
        val attempted = mutableListOf<String>()
        val notice = SolRomAdapter.applyShellPermissionFixes(phone) { command ->
            attempted += command
            0 to "ok"
        }
        assertTrue(attempted.isEmpty())
        assertTrue(notice.contains("权限设置"))
    }

    @Test
    fun cliModeExposesVirtualScreenKernelAndSystemAdminMcpTools() {
        val toolsJson = SolEmbeddedAgentRuntime.buildMcpToolsList().toString()
        assertTrue(toolsJson.contains("sol_vscreen_exec"))
        assertTrue(toolsJson.contains("sol_system_admin"))
        assertTrue(toolsJson.contains("sol_termux_exec"))
        assertTrue(toolsJson.contains("sol_termux_status"))
        assertTrue(toolsJson.contains("sol_task_bridge"))

        val devPrompt = SolEmbeddedAgentRuntime.buildDeveloperInstructions(
            systemPrompt = "test",
            mediaStatus = "",
            liveTaskSummary = "",
            termuxBrief = "python3 + bun ready",
        )
        assertTrue(devPrompt.contains("sol_vscreen_exec"))
        assertTrue(devPrompt.contains("sol_system_admin"))
        assertTrue(devPrompt.contains("CLI Mode"))
    }

    @Test
    fun codexTaskArchitectBuildsDeviceAwarePromptAndStructuredBlueprint() {
        val probe = SolCodexTaskArchitect.AppProbeResult(
            installed = listOf("高德地图(com.autonavi.minimap)"),
            missing = listOf("去哪儿旅行"),
        )
        val req = SolCodexTaskArchitect.buildPlannerRequestText(
            goal = "明天从南通去北京天安门，用去哪儿和高德规划",
            kernelLabel = "后台独立虚拟屏内核 (display=2)",
            foregroundPkg = "com.autonavi.minimap",
            appProbe = probe,
            sysAudit = null,
            termuxTools = listOf("bash", "python3", "bun", "sqlite3"),
            existingBrief = "必须过夜一晚",
        )
        assertTrue(req.contains("后台独立虚拟屏内核"))
        assertTrue(req.contains("高德地图(com.autonavi.minimap)"))
        assertTrue(req.contains("去哪儿旅行"))
        assertTrue(req.contains("termux_exec"))

        val bp = SolCodexTaskArchitect.formatBlueprint(
            rawReply = """
                【硬性约束】
                - 仅用去哪儿与高德
                【顺序执行步骤】
                1. 在应用商店下载安装去哪儿旅行
                2. 打开去哪儿查询南通到北京高铁与酒店
                3. 打开高德地图查询天安门交通与美食
            """.trimIndent(),
            appProbe = probe,
            virtualScreenChannel = "shell_vd",
            virtualScreenActive = true,
            kernelLabel = "后台独立虚拟屏内核 (display=2)",
            usedNativeCodexCli = true,
            elapsedMs = 640L,
        )
        assertTrue(bp.usedNativeCodexCli)
        assertTrue(bp.virtualScreenActive)
        assertEquals(3, bp.milestones.size)
        assertTrue(bp.promptBlock.contains("内置 Codex CLI 规划"))
        assertTrue(bp.promptBlock.contains("去哪儿旅行"))
    }

    @Test
    fun deepSeekSelectionPreservesUserModelsAndKeepsBuiltInFlashDefaults() {
        // Allowed DeepSeek V4.1 Flash identifiers
        assertTrue(SolProviderGateway.isAllowedDeepSeekModel("deepseek-flash"))
        assertTrue(SolProviderGateway.isAllowedDeepSeekModel("deepseek-v4.1-flash"))
        assertTrue(SolProviderGateway.isAllowedDeepSeekModel("deepseek/deepseek-v4.1-flash"))
        val versionedFlashIds = listOf(
            "deepseek-v4.1-flash-1214",
            "deepseek-v4.1-flash-20261227",
            "deepseek-v41-flash-20261227",
            "deepseek-v4-1-flash-20261227",
            "deepseek-flash-20261227",
            "router/deepseek-v4.1-flash-20261227:free",
        )
        for (model in versionedFlashIds) {
            assertTrue("Expected V4.1 Flash model ID to remain allowed: $model", SolProviderGateway.isAllowedDeepSeekModel(model))
            assertTrue(SolProviderGateway.isAllowedDeepSeekModel(model, isBuiltInCharity = true))
            assertEquals(model, SolProviderGateway.enforceDeepSeekV41Flash(model))
        }
        assertEquals("deepseek-flash", SolProviderGateway.enforceDeepSeekV41Flash("deepseek-flash", "https://api.deepseek.com/v1"))
        assertEquals("deepseek-v4.1-flash", SolProviderGateway.enforceDeepSeekV41Flash("deepseek-v4.1-flash", "https://openrouter.ai/api/v1"))

        val ownModels = listOf(
            "deepseek-chat",
            "deepseek-reasoner",
            "deepseek-r1",
            "deepseek-v3",
            "deepseek-v3.2",
            "deepseek-v4-pro",
            "deepseek-pro",
            "deepseek-coder",
            "deepseek-ai/DeepSeek-V3",
            "deepseek/deepseek-chat",
        )
        for (m in ownModels) {
            assertTrue(SolProviderGateway.isAllowedDeepSeekModel(m))
            assertFalse(SolProviderGateway.isAllowedDeepSeekModel(m, isBuiltInCharity = true))
            assertEquals(m, SolProviderGateway.enforceDeepSeekV41Flash(m))
        }

        // Non-DeepSeek models remain 100% untouched
        val others = listOf("gpt-5.4", "claude-sonnet-4-6", "gemini-2.5-flash", "qwen-plus", "glm-4-flash", "ark-code-latest")
        for (m in others) {
            assertTrue(SolProviderGateway.isAllowedDeepSeekModel(m))
            assertEquals(m, SolProviderGateway.enforceDeepSeekV41Flash(m))
        }

        val official = "https://api.deepseek.com/v1"
        assertEquals(ownModels, SolProviderGateway.filterAllowedModels(ownModels, official))
        assertEquals("deepseek-flash", SolProviderGateway.enforceDeepSeekV41Flash("", official))
        assertFalse(SolProviderGateway.selectableModel("deepseek-flash", official, emptyList()))
        assertTrue(SolProviderGateway.selectableModel("deepseek-pro", official, null))
        assertFalse(SolProviderGateway.selectableModel("deepseek-pro", official, listOf("deepseek-flash")))
        assertTrue(SolProviderGateway.selectableModel("deepseek-flash", official, listOf("deepseek-flash")))
        assertTrue(SolProviderGateway.selectableModel("custom-model", "https://relay.example/v1", emptyList()))
        // Model discovery preserves distinct versions, tags and stable ordering.
        val filtered = SolProviderGateway.filterAllowedModels(
            listOf("gpt-5.4", "deepseek-chat", "deepseek-reasoner", "deepseek-flash", "claude-sonnet-4-6"),
            "https://relay.example.com/v1",
        )
        assertEquals(listOf("gpt-5.4", "deepseek-chat", "deepseek-reasoner", "deepseek-flash", "claude-sonnet-4-6"), filtered)
        assertEquals(
            versionedFlashIds.take(5),
            SolProviderGateway.filterAllowedModels(versionedFlashIds.take(5), "https://relay.example.com/v1"),
        )

        // The default remains stable across upgrades.
        assertEquals("deepseek-flash", SolSettingsStore.DEFAULT_BYOK_MODEL)
        assertEquals("deepseek-flash", SolSettingsStore.defaultModelForBaseUrl("https://api.deepseek.com/v1"))
        for (preset in SolProviderGateway.PRESETS) {
            assertTrue(
                "Invalid preset model for ${preset.id}",
                SolProviderGateway.isAllowedDeepSeekModel(preset.defaultModel, preset.defaultBaseUrl),
            )
            for (qm in preset.quickModels) {
                assertTrue(
                    "Invalid quick model for ${preset.id}",
                    SolProviderGateway.isAllowedDeepSeekModel(qm, preset.defaultBaseUrl),
                )
            }
        }
    }
}
