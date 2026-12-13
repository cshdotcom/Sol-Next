package ai.sol.next.bridge

import org.junit.Assert.*
import org.junit.Test

class SolCodexExtensionsTest {
    @Test fun commandArgumentsMatchTheInstalledOfficialCli() {
        fun args(op:SolCodexExtensions.Op,value:String="",extra:String="")=SolCodexExtensions.arguments(op,value,extra)
        assertEquals(listOf("plugin","add","sample@test"),args(SolCodexExtensions.Op.PLUGIN_ADD,"sample@test"))
        assertEquals(listOf("plugin","add","sample","--marketplace","test"),args(SolCodexExtensions.Op.PLUGIN_ADD,"sample","test"))
        assertEquals(listOf("plugin","marketplace","upgrade","--json"),args(SolCodexExtensions.Op.MARKETPLACE_UPGRADE))
        assertEquals(listOf("plugin","marketplace","remove","test","--json"),args(SolCodexExtensions.Op.MARKETPLACE_REMOVE,"test"))
        assertEquals(listOf("mcp","add","server","--url","https://example.org/mcp"),
            args(SolCodexExtensions.Op.MCP_ADD,"server","https://example.org/mcp"))
        assertEquals(listOf("mcp","login","server","--no-browser"),args(SolCodexExtensions.Op.MCP_LOGIN,"server"))
        assertEquals(listOf("login","--device-auth"),args(SolCodexExtensions.Op.LOGIN_DEVICE))
        assertEquals(listOf("login","status"),args(SolCodexExtensions.Op.LOGIN_STATUS))
    }
    @Test fun userInputsCannotInjectCliOptionsOrExposeUrlPasswords() {
        assertTrue(runCatching {SolCodexExtensions.arguments(SolCodexExtensions.Op.PLUGIN_ADD,"--config","")}.isFailure)
        assertTrue(runCatching {SolCodexExtensions.arguments(SolCodexExtensions.Op.MCP_ADD,"server","https://user:pass@example.org")}.isFailure)
        assertTrue(runCatching {SolCodexExtensions.arguments(SolCodexExtensions.Op.MCP_ADD,"bad name","https://example.org")}.isFailure)
        assertTrue(runCatching {SolCodexExtensions.arguments(SolCodexExtensions.Op.MCP_ADD,"server","http://example.org")}.isFailure)
        val literal=SolCodexExtensions.arguments(SolCodexExtensions.Op.MARKETPLACE_ADD,"owner/repo;echo unexpected","")
        assertEquals(listOf("plugin","marketplace","add","owner/repo;echo unexpected"),literal)
    }
    @Test fun importedSkillDescriptionIsReadWithoutExecutingIt() {
        assertEquals("A local test",SolCodexExtensions.skillDescription("---\nname: test\ndescription: \"A local test\"\n---\nDo a task"))
    }

    @Test fun mcpInventoryNeverPrintsStoredEnvironmentOrHeaders() {
        val raw="""warning before JSON
          [{"name":"test","env":{"CUSTOM_CREDENTIAL":"PRIVATE_A"},"http_headers":{"Authorization":"PRIVATE_B"},"url":"https://example.org/mcp"}]"""
        val sanitized=SolCodexExtensions.redactMcpInventory(raw)
        assertTrue("test" in sanitized && "https://example.org/mcp" in sanitized)
        assertFalse("PRIVATE_A" in sanitized || "PRIVATE_B" in sanitized)
    }
}
