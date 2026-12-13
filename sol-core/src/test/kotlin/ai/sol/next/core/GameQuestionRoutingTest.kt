package ai.sol.next.core

import ai.sol.next.core.agent.SolGroundedAgent
import ai.sol.next.core.agent.UiSnapshot
import ai.sol.next.core.graph.CognitiveEvent
import ai.sol.next.core.graph.OsDriverPort
import ai.sol.next.core.net.SolMeshClient
import ai.sol.next.core.rsi.RsiSkillCompiler
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.util.concurrent.TimeUnit

class GameQuestionRoutingTest {
    @Test fun gameGuidesUseConversationWithoutReadingOrControllingThePhone()=runBlocking {
        for(question in listOf("问道怎么玩","问道攻略","怎么玩一把问道")) {
            val server=MockWebServer()
            val dir=Files.createTempDirectory("sol-game-question").toFile()
            server.enqueue(MockResponse().setHeader("Content-Type","text/event-stream").setBody(
                "data: {\"choices\":[{\"delta\":{\"content\":\"先了解新手引导中的技能与任务规则，再按自己的角色选择玩法。\"}}]}\n\n"+
                "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n"))
            server.start()
            try {
                var captures=0
                var actions=0
                val os=object:OsDriverPort {
                    override fun isConnected()=true
                    override fun currentForegroundPackage()="com.gbits.atm"
                    override fun readUiGraphSummary():String {captures++;return ""}
                    override suspend fun tap(xNorm:Int,yNorm:Int):String {actions++;return ""}
                    override suspend fun swipe(x1:Int,y1:Int,x2:Int,y2:Int,durationMs:Long):String {actions++;return ""}
                    override suspend fun openApp(query:String):String {actions++;return ""}
                    override suspend fun globalAction(action:String):String {actions++;return ""}
                    override suspend fun captureGroundedSnapshot(includeAnnotatedImage:Boolean,encodeImage:Boolean):UiSnapshot? {captures++;return null}
                }
                val mesh=SolMeshClient(routerBaseUrl="",deepseekBaseUrl=server.url("/v1").toString().trimEnd('/'),deepseekApiKey="test-key")
                val agent=SolGroundedAgent(mesh,RsiSkillCompiler(dir.resolve("skills.json")),os)
                val events=withTimeout(8_000L) {agent.execute(question).toList()}
                assertEquals(question,0,captures)
                assertEquals(question,0,actions)
                assertTrue(events.any {it is CognitiveEvent.Completed})
                val sent=server.takeRequest(1,TimeUnit.SECONDS)
                assertNotNull(sent)
                assertFalse(sent!!.body.readUtf8().contains("\"tools\""))
            } finally {server.shutdown();dir.deleteRecursively()}
        }
    }
}
