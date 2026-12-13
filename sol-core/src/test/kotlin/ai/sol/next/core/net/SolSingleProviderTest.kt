package ai.sol.next.core.net

import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.TimeUnit

class SolSingleProviderTest {
    private fun response(text:String)=MockResponse().setHeader("Content-Type","application/json")
        .setBody("""{"choices":[{"message":{"content":"$text"}}],"usage":{"prompt_tokens":1,"completion_tokens":1}}""")
    private fun snap(server:MockWebServer,model:String,key:String)=SolMeshClient.PrimaryRouteSnapshot(
        server.url("/v1").toString(),key,model,protocol="openai",suppressCloudFallback=true)
    @Test fun planningAndOrdinaryCallsKeepTheConfiguredProvider()=runBlocking {
        MockWebServer().use { server ->
            val mesh=SolMeshClient(routerBaseUrl="",deepseekBaseUrl="",worldDirectUrl="",worldPublicUrl="",
                publicEngineUrl="",primaryRouteSnapshotProvider={snap(server,"chosen-model","fixture-key")},
                hedgedRacingEnabledProvider={false},transientRetryBaseDelayMs=0)
            for(hint in listOf("codex_plan_text_only","codex_chat_text_only","quick_chat")) {
                server.enqueue(response("done"))
                val result=mesh.streamChat(messages=listOf(SolMeshClient.ChatMessage("user","check")),taskHint=hint)
                assertEquals("done",result.text)
                val req=checkNotNull(server.takeRequest(1,TimeUnit.SECONDS))
                assertEquals("Bearer fixture-key",req.getHeader("Authorization"))
                assertEquals("chosen-model",Json.parseToJsonElement(req.body.readUtf8()).jsonObject["model"]?.jsonPrimitive?.content)
            }
            assertEquals(3,server.requestCount)
        }
    }
}
