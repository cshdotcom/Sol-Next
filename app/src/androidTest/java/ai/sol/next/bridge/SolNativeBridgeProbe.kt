// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import ai.sol.next.SolNextApp
import ai.sol.next.core.hyper.SolBuilderModelSelector
import ai.sol.next.core.net.SolMeshClient
import android.os.Bundle
import android.os.SystemClock
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.*
import org.json.JSONObject

/** Only the upstream model is synthetic. Runs the shipped CLI, HTTP adapter, MCP and device tool. */
internal object SolNativeBridgeProbe {
    suspend fun run(app: SolNextApp, screen: Boolean, timedFeed: Boolean = false, serial:Boolean=false, checkInstructions: Boolean = false): Bundle = withContext(Dispatchers.IO) {
        val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).apply { soTimeout=35000 }
        val url = "http://127.0.0.1:${server.localPort}/v1"
        val model = "gpt-5.4"
        val selected = SolBuilderModelSelector.SelectedBuilderRoute(
            SolBuilderModelSelector.CandidateModel("probe",model,url,model,"","openai_chat",true),
            SolMeshClient.PrimaryRouteSnapshot(url,"",model,"openai_chat",true),
            "low",false,100)
        val config = File(SolCodexExtensions(app).runtimeHome(),"config.toml")
        val before = config.takeIf { it.exists() }?.readText()
        val logs = CopyOnWriteArrayList<String>()
        val trace = CopyOnWriteArrayList<String>()
        val t0 = SystemClock.elapsedRealtime()
        val runtime = SolEmbeddedAgentRuntime(app,app.workbenchRuntime) { event ->
            trace += "${SystemClock.elapsedRealtime()-t0}ms $event"
        }
        val names = mutableListOf<String>()
        val upstream = async {
            repeat(if(checkInstructions) 1 else if(serial) 3 else 2) { n ->
                server.accept().use { socket ->
                    socket.soTimeout=15000
                    val source=java.io.ByteArrayOutputStream()
                    val input=socket.getInputStream().buffered()
                    fun line():String {
                        while(source.size() < 8192) {
                            val b=input.read()
                            check(b>=0)
                            if (b==10) break
                            source.write(b)
                        }
                        val text=source.toString("UTF-8").trim()
                        source.reset()
                        return text
                    }
                    check(line().startsWith("POST /v1/chat/completions "))
                    var length=0
                    while(true) {
                        val header=line()
                        if(header.isEmpty()) break
                        if(header.startsWith("content-length:",true))length=header.substringAfter(':').trim().toInt()
                    }
                    check(length in 1..2_000_000)
                    val bytes=ByteArray(length)
                    java.io.DataInputStream(input).readFully(bytes)
                    val body=JSONObject(String(bytes,Charsets.UTF_8))
                    check(body.getString("model")==model)
                    val reply=if (checkInstructions) {
                        val messages = body.getJSONArray("messages").toString()
                        val rule = SolWebInstructions.PARALLEL_AGENTS_INSTRUCTION
                        check(messages.indexOf(rule) >= 0 && messages.indexOf(rule) == messages.lastIndexOf(rule)) {
                            "Expected one copy of the global instruction in the model request"
                        }
                        """{"content":"SOL_DEVICE_RESULT_OK"}"""
                    } else if(n==0) {
                        val tools=body.getJSONArray("tools")
                        for(i in 0 until tools.length())names+=tools.getJSONObject(i).getJSONObject("function").getString("name")
                        val name = names.singleOrNull { it.endsWith(if (screen) "sol_vscreen_exec" else "sol_hyper_context") }
                        val arguments = JSONObject.quote(when {
                            serial -> """{"goal":"打开行程样例","await_result":false,"timeout_sec":25}"""
                            timedFeed -> """{"goal":"打开晴朗样例","timeout_sec":25}"""
                            screen -> """{"goal":"打开系统设置","timeout_sec":18}"""
                            else -> "{}"
                        })
                        if(name==null) """{"content":"NO_DEVICE_TOOL"}"""
                        else """{"tool_calls":[{"type":"function","id":"call_context","function":{"name":"$name","arguments":$arguments}}]}"""
                    } else {
                        val messages = body.getJSONArray("messages")
                        val result=(0 until messages.length()).map { messages.getJSONObject(it) }
                            .last { it.optString("role") == "tool" }.optString("content")
                        check(result.isNotBlank())
                        if(serial && n==2) {
                            check("勿重放" in result) { result.takeLast(240) }
                            """{"content":"SOL_DEVICE_RESULT_OK"}"""
                        } else {
                            if(screen)check("verified=true" in result && (!timedFeed || "每条停留 3 秒" in result)) { result.takeLast(260) }
                            if(serial) {
                                check("@行程样例" in result && "@晴朗样例" in result) { result.takeLast(240) }
                                val name=names.single { it.endsWith("sol_vscreen_exec") }
                                val arguments=JSONObject.quote("""{"goal":"打开行程样例","await_result":false}""")
                                """{"tool_calls":[{"type":"function","id":"call_again","function":{"name":"$name","arguments":$arguments}}]}"""
                            } else """{"content":"SOL_DEVICE_RESULT_OK"}"""
                        }
                    }
                    val data="""{"choices":[{"message":$reply}]}""".toByteArray()
                    socket.getOutputStream().apply {
                        write("HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Type: application/json\r\nContent-Length: ${data.size}\r\n\r\n".toByteArray())
                        write(data);flush()
                    }
                }
            }
        }
        try {
            val res = withTimeout(40000) {
                runtime.executeTurn(if(serial) "打开行程样例，确认显示行程样例，然后打开晴朗样例，确认显示晴朗样例" else if(timedFeed) "打开晴朗样例刷三个短视频，每个视频刷三秒钟" else if(screen) "打开系统设置" else "看一下手机当前虚拟屏和热控状态","",emptyList(),selected,
                    { trace += "${SystemClock.elapsedRealtime()-t0}ms status" }, logs::add,
                    { trace += "${SystemClock.elapsedRealtime()-t0}ms text" })
            }
            check(res?.reply?.trim()=="SOL_DEVICE_RESULT_OK") {
                "reply=${res?.reply?.take(42)} events=${logs.size} trace=${trace.joinToString().takeLast(650)} tools=${names.take(24)}"
            }
            upstream.await()
            if (checkInstructions) {
                check(before == config.takeIf { it.exists() }?.readText())
                return@withContext Bundle().apply { putString("nativeInstructionWire", "OK") }
            }
            if (screen) {
                check(logs.count { "虚拟屏执行内核返回" in it }==1)
                withTimeout(3000) {
                    while (!app.dualDriver.isBackgroundDisplayActive() ||
                        app.dualDriver.currentForegroundPackage() != (if (timedFeed || serial) "dev.solqa.cardfixture" else "com.android.settings")) delay(75)
                }
            } else check(logs.any { "检查虚拟屏" in it })
            check(before == config.takeIf { it.exists() }?.readText())
            check(names.any { it.endsWith("sol_vscreen_exec") })
            Bundle().apply {
                putLong("nativeRoundTripMs",SystemClock.elapsedRealtime()-t0)
                putInt("nativeTools",names.size)
                putString("nativeTiming", trace.joinToString(" | ") {
                    it.substringBefore(" authenticated=").substringBefore("Model metadata").substringBefore("exit=")
                })
                putBoolean(if (serial) "nativeSerial" else if (timedFeed) "nativeTimedFeed" else if (screen) "nativeVirtualSettings" else "nativeMcpDeviceRead",true)
                putBoolean("preservedConfig",true)
            }
        } finally { upstream.cancel(); server.close(); runtime.stopProxy() }
    }
}
