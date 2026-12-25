package ai.sol.next.bridge

import ai.sol.next.SolNextApp
import android.os.Bundle
import java.util.UUID

/** Official CLI commands against an isolated test application's own extension directory. */
object SolCodexExtensionsProbe {
    suspend fun run(app:SolNextApp):Bundle {
        check(app.packageName in setOf("ai.sol.next.coretest","ai.sol.next.codextest"))
        val result=Bundle()
        val client=SolCodexExtensions(app)
        val suffix=UUID.randomUUID().toString().replace("-","").take(8)
        val skill="sol-probe-$suffix"
        val mcp="sol_probe_$suffix"
        val version=client.command(SolCodexExtensions.Op.VERSION)
        check(version.exitCode==0 && "0.181.0-alpha.15" in version.output)
        result.putString("codexVersion",version.output.lineSequence().firstOrNull {"codex-cli" in it}.orEmpty())
        val markdown="---\nname: $skill\ndescription: Synthetic local skill used only by the Sol acceptance probe.\n---\nReturn SYNTHETIC_SKILL_OK.\n"
        try {
            val added=client.installSkill(skill,markdown,confirmed=true)
            check(added.name==skill)
            check(SolCodexExtensions(app).skills().any {it.name==skill && it.description.contains("Synthetic")})
            result.putBoolean("codexSkillPersisted",true)
            val installed=client.addMcpStdio(mcp,listOf("/system/bin/echo","synthetic-mcp"),confirmed=true)
            check(installed.exitCode==0) {installed.output}
            val listed=SolCodexExtensions(app).command(SolCodexExtensions.Op.MCP_LIST)
            check(listed.exitCode==0 && mcp in listed.output && "synthetic-mcp" in listed.output)
            result.putBoolean("codexMcpPersisted",true)
            val markets=client.command(SolCodexExtensions.Op.MARKETPLACE_LIST)
            check(markets.exitCode==0){markets.output}
            result.putBoolean("codexMarketplaceList",true)
            val plugins=client.command(SolCodexExtensions.Op.PLUGIN_LIST)
            check(plugins.exitCode==0){plugins.output}
            result.putBoolean("codexPluginList",true)
        } finally {
            client.removeSkill(skill,confirmed=true)
            client.command(SolCodexExtensions.Op.MCP_REMOVE,mcp,confirmed=true)
        }
        check(client.skills().none {it.name==skill})
        val left=client.command(SolCodexExtensions.Op.MCP_LIST)
        check(left.exitCode==0 && mcp !in left.output)
        result.putBoolean("codexExtensionsCleanup",true)
        return result
    }
}
