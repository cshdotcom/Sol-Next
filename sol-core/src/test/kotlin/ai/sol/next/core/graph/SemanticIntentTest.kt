package ai.sol.next.core.graph

import ai.sol.next.core.graph.UnifiedInput.Route
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class SemanticIntentTest {
    @Test fun unknownPhrasingCanBePromotedWithoutGeneratingControlText()=runTest {
        val c=SemanticIntent.Context("该来点提神的音乐了，随便来两首",false)
        val local=UnifiedInput.route(c.text)
        assertEquals(Route.CHAT, local)
        var calls=0
        val decision=SemanticIntent.resolve(c,local){_,input->
            calls++
            assertTrue(input.contains(c.text))
            """{"label":"TASK"}"""
        }
        assertEquals(Route.TASK,decision)
        assertEquals(1,calls)
    }

    @Test fun invalidOrOutOfScopeModelResponsesCannotSupplyAnAction() {
        for(text in listOf("ADD","STEER","TASK: open settings", """{"label":"TASK","target":"anything"}""",
            """["TASK"]""","CHAT or TASK","", """{"role":"TASK"}"""))
            assertNull(text,SemanticIntent.decode(text,false))
        assertNull(SemanticIntent.decode("TASK",true))
        assertEquals(Route.STEER,SemanticIntent.decode("steer",true))
        assertEquals(Route.ADD,SemanticIntent.decode("""{"route":"ADD"}""",true))
        assertEquals(Route.CHAT,SemanticIntent.decode("\"CHAT\"",false))
    }

    @Test fun protectedTurnsAndExplicitOperationsUseNoModelRoundTrip()=runTest {
        for(text in listOf("教我怎么使用手机","不要操作，只解释","“打开相册”是什么意思","打开相册","玩一把问道","/assist")) {
            val route=UnifiedInput.route(text)
            val c=SemanticIntent.Context(text,false)
            assertFalse(text,SemanticIntent.needsModel(c,route))
            assertEquals(route,SemanticIntent.resolve(c,route){_,_->error("unnecessary query")})
        }
        val answer=SemanticIntent.Context("傍晚五点",true,"查车次",true)
        assertFalse(SemanticIntent.needsModel(answer,Route.STEER))
    }

    @Test fun meaningDependsOnTheCurrentTaskAndCancellationPropagates()=runTest {
        val c=SemanticIntent.Context("南门那边吧",true,"选一个接车地点")
        assertEquals(Route.STEER,SemanticIntent.resolve(c,Route.CHAT){ _,prompt->
            assertTrue(prompt.contains(c.goal))
            "STEER"
        })
        val input=c.copy(running=false)
        assertFalse(SemanticIntent.payload(input).contains(c.goal))
        assertEquals(Route.CHAT,SemanticIntent.resolve(input,Route.CHAT){_,_->error("offline")})
        try {
            SemanticIntent.resolve(input,Route.CHAT){_,_->throw CancellationException()}
            fail("must cancel")
        } catch(_:CancellationException) {}
    }
}
