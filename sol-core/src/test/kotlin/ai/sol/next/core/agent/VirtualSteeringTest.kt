// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.core.agent

import ai.sol.next.core.graph.CognitiveEvent
import ai.sol.next.core.graph.LiveSteerBus
import ai.sol.next.core.graph.OsDriverPort
import ai.sol.next.core.net.SolMeshClient
import ai.sol.next.core.net.SolQuicTransportPort
import ai.sol.next.core.rsi.RsiSkillCompiler
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class VirtualSteeringTest {
    @Test fun pendingInstructionNeverStartsAnOldRequestAndDoesNotWakeItsPeer() = runBlocking {
        val left = LiveSteerBus("left")
        val right = LiveSteerBus("right")
        val ready = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val peer = async { right.inferWhileCurrent { ready.complete(Unit); release.await(); "right" } }
        ready.await()
        left.enqueue("换一个目标")
        assertNull(left.inferWhileCurrent<String> { error("stale request") })
        assertFalse(peer.isCompleted)
        release.complete(Unit)
        assertEquals("right", peer.await())
        assertEquals(1, left.consumePending()?.consumedCount)
        assertEquals("left", left.inferWhileCurrent { "left" })
    }

    @Test fun cancellationPropagatesAndHandbackNeverFabricatesUserInput() = runBlocking {
        val bus = LiveSteerBus("one")
        val started = CompletableDeferred<Unit>()
        val job = async { bus.inferWhileCurrent<String> { started.complete(Unit); awaitCancellation() } }
        started.await()
        job.cancelAndJoin()
        assertTrue(job.isCancelled)
        bus.invalidateObservation()
        assertTrue(bus.needsReplan())
        assertFalse(bus.hasPending())
        assertNull(bus.consumePending())
        assertTrue(bus.consumeObservationInvalidation())
        assertFalse(bus.consumeObservationInvalidation())
        assertEquals(0, bus.totalCount())
        assertFalse(bus.needsReplan())
    }

    private class Scene : OsDriverPort {
        val clicks = mutableListOf<Int?>()
        var frame = 0L
        var newPage = false
        var firstLabel = "紫菀"
        var approvals = 0
        var approve: () -> Boolean = { false }
        override fun isConnected() = true
        override fun isBackgroundDisplayActive() = true
        override fun currentForegroundPackage() = "fixture.deck"
        override fun readUiGraphSummary() = "fixture.deck"
        override suspend fun tap(xNorm:Int,yNorm:Int):String = error("unexpected tap")
        override suspend fun swipe(x1:Int,y1:Int,x2:Int,y2:Int,durationMs:Long):String = error("unexpected swipe")
        override suspend fun openApp(query:String):String = error("unexpected launch")
        override suspend fun globalAction(action:String):String = error("unexpected navigation")
        override suspend fun requestUserConfirmation(title:String,detail:String):Boolean {
            approvals++
            return approve()
        }
        override suspend fun captureGroundedSnapshot(includeAnnotatedImage:Boolean):UiSnapshot {
            val rows = listOf(firstLabel,"丁香", if(newPage)"重读页" else "菜单",
                if(clicks.isEmpty())"列表" else "丁香详情页")
            return UiSnapshot(++frame,21,mode="background_virtual_display",pkg=currentForegroundPackage(),
                activity="Fixture",structuralHash=rows.joinToString(),elements=rows.mapIndexed { i,label ->
                    UiElement(i+1,"btn",label,bounds=UiBounds(80,90+i*152,720,190+i*152),clickable=true)
                })
        }
        override suspend fun groundedClick(id:Int?,text:String?,xNorm:Int?,yNorm:Int?,longPress:Boolean,
            longPressDurationMs:Long):GroundedActionResult {
            clicks+=id
            return GroundedActionResult(true,"已点击","fixture")
        }
    }

    private class Transport(val reply: suspend (Int,String)->Pair<String,String>) : SolQuicTransportPort {
        var calls = 0
        override val isAvailable=true
        override val engineLabel="fixture"
        override suspend fun warmEndpoint(url:String,headers:Map<String,String>)="h3" to 0L
        override suspend fun streamPostLines(url:String,headers:Map<String,String>,bodyUtf8:ByteArray,
            readTimeoutMs:Long,onHeaders:((Int,String,Map<String,String>)->Unit)?,onLine:(String)->Unit
        ):SolQuicTransportPort.StreamResponse {
            if(++calls > 5)throw CancellationException("Unexpected round")
            val (name,arguments)=reply(calls,bodyUtf8.decodeToString())
            val h=mapOf("content-type" to "text/event-stream")
            onHeaders?.invoke(200,"h3",h)
            onLine("""data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_$calls","type":"function","function":{"name":"$name","arguments":${JsonPrimitive(arguments)}}}]}}]}""")
            onLine("""data: {"choices":[{"delta":{},"finish_reason":"tool_calls"}]}""")
            onLine("data: [DONE]")
            return SolQuicTransportPort.StreamResponse(200,"h3",h)
        }
    }

    private suspend fun execute(scene:Scene,bus:LiveSteerBus,transport:Transport,
        gate:suspend ()->Unit={}) : List<CognitiveEvent> {
        val file=File.createTempFile("steer", ".json")
        try {
            val url="https://fixture.invalid/v1"
            val mesh=SolMeshClient(routerBaseUrl="",deepseekBaseUrl=url,deepseekApiKey="fixture",
                quicTransport=transport,hedgedRacingEnabledProvider={false},
                primaryRouteSnapshotProvider={SolMeshClient.PrimaryRouteSnapshot(
                    url,"fixture",SolMeshClient.DEFAULT_MODEL,"openai",suppressCloudFallback=true)})
            return withTimeout(6000) {
                SolGroundedAgent(mesh,RsiSkillCompiler(file),scene,
                    sensitivePolicyProvider = { SolSensitiveGuard.SensitivePolicy(allowSensitiveAppsAndSystem=false) })
                    .execute(bus.rootGoal,steerBus=bus,pauseGate=gate).toList()
            }
        } finally {
            file.delete()
            File(file.parentFile,file.name+".bak").delete()
        }
    }

    private val finish = "task_finish" to """{"status":"done","summary":"已打开丁香详情页","evidence":"显示丁香详情页"}"""
    private val click = "ui_click" to """{"id":2}"""

    @Test fun steerCancelsInferenceButDispatchesOnlyTheReplannedClick() = runBlocking {
        val bus=LiveSteerBus("在当前应用点击紫菀，核对详情页")
        val scene=Scene()
        val ready=CompletableDeferred<Unit>()
        val cancelled=CompletableDeferred<Unit>()
        var sawSteer=false
        val fake=Transport { n,body -> when(n) {
            1 -> try { ready.complete(Unit); awaitCancellation() } finally { cancelled.complete(Unit) }
            2 -> {sawSteer=body.contains("改点丁香");click}
            else -> finish
        }}
        val events=async { execute(scene,bus,fake) }
        withTimeout(4000) { ready.await() }
        bus.enqueue("改点丁香")
        withTimeout(1000) { cancelled.await() }
        events.await()
        assertTrue(sawSteer)
        assertEquals(listOf(2),scene.clicks)
    }

    @Test fun aFastTakeoverAfterInferenceInvalidatesActionAndReadsFreshPage() = runBlocking {
        val bus=LiveSteerBus("在当前应用点击紫菀，核对详情页")
        val scene=Scene()
        var requestHandback=false
        var sawFresh=false
        val fake=Transport { n,body -> when(n) {
            1 -> { requestHandback=true; "ui_click" to """{"id":1}""" }
            2 -> { sawFresh=body.contains("重读页");click }
            else -> finish
        }}
        execute(scene,bus,fake) {
            if(requestHandback) {
                requestHandback=false
                scene.newPage=true
                bus.invalidateObservation()
            }
        }
        assertTrue(sawFresh)
        assertEquals(listOf(2),scene.clicks)
    }

    @Test fun checkoutIsStillHandedToTheUserWithoutAskingTheModel() = runBlocking {
        val scene=Scene().apply { firstLabel="确认支付" }
        val fake=Transport { _,_ -> error("never ask the model on a protected page") }
        val events=execute(scene,LiveSteerBus("在当前应用查看详情"),fake)
        assertFalse(events.filterIsInstance<CognitiveEvent.Completed>().single().verified)
        assertEquals(0,fake.calls)
        assertTrue(scene.clicks.isEmpty())
    }

    @Test fun staleApprovalIsNotAnAuthorizationForChangedPage() = runBlocking {
        val bus=LiveSteerBus("在当前应用查看详情")
        val scene=Scene().apply {
            firstLabel="永久删除"
            approve={bus.invalidateObservation();firstLabel="紫菀";newPage=true;true}
        }
        var refreshed=false
        val fake=Transport { n,body -> when(n) {
            1 -> "ui_click" to """{"id":1,"reason":"永久删除"}"""
            2 -> {refreshed=body.contains("重读页");click}
            else -> finish
        }}
        execute(scene,bus,fake)
        assertEquals(1,scene.approvals)
        assertTrue(refreshed)
        assertEquals(listOf(2),scene.clicks)
    }
}

