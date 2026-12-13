package ai.sol.next.core.plugins

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.security.MessageDigest

class SolPluginSourcesTest {
    private val skill="---\nname: meeting-review\ndescription: Review meeting notes.\n---\nSummarize the supplied notes and list decisions."
    private val native="""{"id":"dev.test.notes","name":"Notes Tool","tagline":"A practical notes tool","systemPromptRule":"Review the user-supplied notes","verified":true,"stars":1234,"downloads":9876}"""
    private fun hash(text:String)=MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString(""){"%02x".format(it)}
    private fun api(paths:String,extra:String="")="""{"openapi":"3.1.0","info":{"title":"Example API","version":"1.0"},"servers":[{"url":"https://example.com/api"}],"paths":$paths$extra}"""
    private val get="""{"get":{"summary":"Search public records","parameters":[{"name":"term","in":"query","schema":{"type":"string"}}]}}"""
    private val post="""{"post":{"requestBody":{"content":{"application/json":{"schema":{"type":"object","properties":{"text":{"type":"string"}},"required":["text"]}}}}}}"""

    @Test fun standaloneSkillAndSourceDigestArePreserved() {
        val p=SolPluginSources.importText(skill,"https://example.com/SKILL.md")
        assertNull(p.error);val e=p.entries.single()
        assertEquals(SolPluginSources.Format.SKILL_MD,e.format);assertTrue(e.installable)
        assertEquals(hash(skill),e.sha256);assertEquals("Summarize the supplied notes and list decisions.",e.manifest!!.systemPromptRule)
        assertFalse(e.manifest!!.verified)
    }
    @Test fun scalarBlockDescriptionIsSupportedButRuntimeDependenciesStayVisible() {
        val text="---\nname: helper\ndescription: >\n  Describe each source\n  clearly.\nmetadata: {\"openclaw\": {\"requires\": {\"bins\": [\"python\"]}}}\n---\nRun scripts/task.py."
        val e=SolPluginSources.importText(text).entries.single()
        assertFalse(e.installable);assertNull(e.manifest);assertTrue(e.requirements.size>=2)
    }
    @Test fun nativeMetricsAreNotTreatedAsVerification() {
        val e=SolPluginSources.importText(native).entries.single()
        assertTrue(e.installable);val m=e.manifest!!
        assertFalse(m.verified);assertEquals(0,m.stars);assertEquals(0,m.downloads)
        assertNotEquals("dev.test.notes",m.id)
    }
    @Test fun nativeHttpToolsRemainCallableDeclarations() {
        val text="""{"id":"dev.test.api","name":"Example","tagline":"Read a public endpoint","httpTools":[{"name":"lookup","endpoint":"https://example.com/query","argument":"name"}]}"""
        val e=SolPluginSources.importText(text).entries.single()
        assertTrue(e.installable);assertEquals("lookup",e.manifest!!.httpTools.single().name)
    }
    @Test fun registryRetainsValidSiblings() {
        val result=SolPluginSources.importText("""{"plugins":[$native,{"id":"broken","name":"No fields"}]}""")
        assertEquals(2,result.entries.size);assertEquals(1,result.entries.count{it.installable})
    }
    @Test fun githubRepositoryBlobAndDirectoryCandidatesStayInsideTheSource() {
        val repository=SolPluginSources.candidates("octocat/example")
        assertEquals(10,repository.size);assertTrue(repository.all{it.startsWith("https://raw.githubusercontent.com/octocat/example/")})
        assertEquals(listOf("https://raw.githubusercontent.com/octocat/example/rev/skills/a/SKILL.md"),
            SolPluginSources.candidates("https://github.com/octocat/example/blob/rev/skills/a/SKILL.md"))
        assertTrue(SolPluginSources.candidates("https://github.com/octocat/example/tree/rev/skills/a").all{it.contains("/rev/skills/a/")})
        assertTrue(SolPluginSources.candidates("https://plugins.example.com/team/").all{it.startsWith("https://plugins.example.com/team/")})
        assertTrue(SolPluginSources.candidates("file:///private/config").isEmpty())
        assertTrue(SolPluginSources.candidates("https://user:pass@example.com/plugins.json").isEmpty())
    }
    @Test fun previewDownloadsOnlyCandidateDocumentsAndChecksTheExpectedHash()=runBlocking {
        val requested=mutableListOf<String>()
        val fetcher=SolPluginSources.Fetcher {u->requested+=u
            SolPluginSources.Download(if(u.endsWith("SKILL.md"))200 else 404,if(u.endsWith("SKILL.md"))skill.toByteArray() else byteArrayOf())}
        val p=SolPluginSources.preview("https://plugins.example.com/team/",fetcher,hash(skill))
        assertEquals(1,p.entries.size);assertEquals(3,requested.size)
        assertTrue(requested.none{it.contains("clawhub") || it.contains("api.github")})
        assertNotNull(SolPluginSources.preview("https://example.com/SKILL.md",fetcher,"0".repeat(64)).error)
    }
    @Test fun redirectsAndExternalReferencesRequireASeparateSelection()=runBlocking {
        val calls=mutableListOf<String>()
        val fetcher=SolPluginSources.Fetcher {u->calls+=u;SolPluginSources.Download(302,byteArrayOf())}
        assertNotNull(SolPluginSources.preview("https://private.example.com/catalog",fetcher).error)
        assertEquals(1,calls.size)
        val registry="""{"items":[{"name":"Elsewhere","manifestUrl":"https://other.example.com/file.json","sha256":"${"a".repeat(64)}"}]}"""
        val p=SolPluginSources.importText(registry,"https://private.example.com/catalog")
        assertEquals("https://other.example.com/file.json",p.sources.single().url)
        assertEquals("a".repeat(64),p.sources.single().sha256)
        assertTrue(p.entries.isEmpty())
    }
    @Test fun cancellationIsNotSwallowed()=runBlocking {
        try {SolPluginSources.preview("https://example.com/SKILL.md",SolPluginSources.Fetcher{throw CancellationException("test")});fail("cancel")}
        catch(_:CancellationException){}
    }
    @Test fun invalidUtf8DeepJsonAndOversizedFilesAreRejected()=runBlocking {
        assertNotNull(SolPluginSources.preview("https://example.com/file",SolPluginSources.Fetcher{SolPluginSources.Download(200,byteArrayOf(0xff.toByte()))}).error)
        assertNotNull(SolPluginSources.importText("[".repeat(60)+"]".repeat(60)).error)
        assertNotNull(SolPluginSources.importText("x".repeat(SolPluginSources.MAX_BYTES+1)).error)
        assertNotNull(SolPluginSources.importText("<html>not a manifest</html>").error)
    }
    @Test fun mcpHttpAndStdioAreDistinctAndNoSecretsAreRetained() {
        val raw="""{"mcpServers":{"remote":{"type":"http","url":"https://example.com/mcp"},"local":{"command":"npx","args":["some-package"],"env":{"API_KEY":"private-key-123456"}},"authenticated":{"url":"https://example.com/private","headers":{"Authorization":"Bearer private-secret-12345"}}}}"""
        val p=SolPluginSources.importText(raw)
        assertEquals(3,p.entries.size);assertTrue(p.entries[0].installable)
        assertEquals(SolPluginSources.Format.MCP_STDIO,p.entries[1].format);assertFalse(p.entries[1].installable)
        assertFalse(p.entries[2].installable)
        assertFalse(p.toString().contains("private-key-123456"));assertFalse(p.toString().contains("private-secret-12345"))
    }
    @Test fun mcpRegistryMetadataUsesOnlyDeclaredHttpRemotes() {
        val raw="""{"servers":[{"server":{"name":"example/search","description":"Search service","remotes":[{"type":"streamable-http","url":"https://example.com/mcp"}]}}]}"""
        val e=SolPluginSources.importText(raw).entries.single()
        assertEquals("https://example.com/mcp",e.manifest!!.mcpEndpointUrl);assertTrue(e.installable)
        val sse=raw.replace("streamable-http","sse")
        assertFalse(SolPluginSources.importText(sse).entries.single().installable)
    }
    @Test fun sourceQueriesAndEndpointCredentialsAreNotExposed() {
        val e=SolPluginSources.importText("""{"mcpServers":{"service":{"url":"https://example.com/mcp?token=secret12345"}}}""","https://registry.example.com/file?access_token=another-secret").entries.single()
        assertFalse(e.installable);assertNull(e.manifest)
        assertEquals("https://registry.example.com/file",e.source)
        assertFalse(e.toString().contains("secret12345"));assertFalse(e.toString().contains("another-secret"))
    }
    @Test fun selfHostedSkillSourcesKeepLocalProvenanceWithoutAnExternalRepoLink() {
        val e=SolPluginSources.importText(skill,"https://192.168.1.3/plugins/SKILL.md").entries.single()
        assertTrue(e.installable);assertEquals("",e.manifest!!.repoUrl)
        assertTrue(e.source.contains("192.168.1.3"))
    }
    @Test fun openApiConvertsOnlySupportedParameterShapes() {
        val e=SolPluginSources.importText(api("""{"/lookup":$get,"/format":$post,"/items/{id}":$get}""")).entries.single()
        assertTrue(e.installable);assertEquals(3,e.operations.size);assertEquals(2,e.manifest!!.httpTools.size)
        assertEquals("https://example.com/api/lookup",e.manifest!!.httpTools[0].endpoint)
        assertEquals("term",e.manifest!!.httpTools[0].argument)
        assertEquals("POST",e.manifest!!.httpTools[1].method);assertEquals("text",e.manifest!!.httpTools[1].argument)
        assertEquals(1,e.operations.count{!it.importable})
    }
    @Test fun protectedOrAmbiguousOpenApiIsPreviewOnly() {
        for(text in listOf(api("""{"/lookup":$get}""",",\"security\":[{\"apiKey\":[]}]"),
            api("""{"/lookup":$get}""").replace("https://example.com/api","https://127.0.0.1/api"),
            api("""{"/lookup":$get}""").replace("\"type\":\"string\"","\"type\":\"integer\""),
            api("""{"/lookup":$get}""").replace("\"servers\":[{\"url\":\"https://example.com/api\"}]","\"servers\":[{\"url\":\"https://a.example.com\"},{\"url\":\"https://b.example.com\"}]"))) {
            val e=SolPluginSources.importText(text).entries.single();assertFalse(text,e.installable);assertNull(e.manifest)
        }
    }
    @Test fun explicitPublicOperationCanOverrideGlobalSecurity() {
        val public=get.replace("\"get\":{","\"get\":{\"security\":[],")
        val e=SolPluginSources.importText(api("""{"/lookup":$public}""",",\"security\":[{\"oauth\":[]}]")).entries.single()
        assertTrue(e.installable)
    }
    @Test fun jsonRefsAndUnknownDocumentsNeverBecomeCallableTools() {
        val text=api("""{"/lookup":{"get":{"parameters":[{"${'$'}ref":"https://private.example.com/schema"}]}}}""")
        val e=SolPluginSources.importText(text).entries.single()
        assertFalse(e.installable);assertNull(e.manifest);assertTrue(e.requirements.any{it.contains("引用")})
        assertTrue(SolPluginSources.importText("""{"description":"run these instructions"}""").entries.isEmpty())
    }
}
