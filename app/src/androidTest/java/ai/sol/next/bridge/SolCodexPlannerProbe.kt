package ai.sol.next.bridge

import ai.sol.next.SolNextApp
import android.os.Bundle
import android.os.SystemClock
import kotlinx.coroutines.*
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** Official installed CLI + real loopback HTTP + synthetic model. No user provider settings are changed. */
object SolCodexPlannerProbe {
    suspend fun run(app:SolNextApp):Bundle {
        check(app.packageName in setOf("ai.sol.next.coretest","ai.sol.next.codextest"))
        val out=Bundle()
        val events=CopyOnWriteArrayList<String>()
        val chunks=CopyOnWriteArrayList<String>()
        val calls=AtomicInteger()
        val begun=SystemClock.elapsedRealtime()
        val expected="核对海城到湖城的交通日期\n核对湖城一晚住宿"
        val planner=SolCodexPlanner(app,synthetic={ messages,emit ->
            check(messages.any {"每个城市住一晚" in it.content})
            check(messages.all {it.toolCalls.isEmpty()})
            calls.incrementAndGet()
            emit("核对海城到湖城的交通日期\n")
            delay(25)
            emit("核对湖城一晚住宿")
            expected
        })
        val answer=planner.run("每个城市住一晚",listOf("user" to "从海城去湖城"),true,events::add,chunks::add)
        check(answer.trim()==expected)
        check(chunks.joinToString("")==expected)
        check(calls.get()==1)
        out.putLong("codexPlanMs",SystemClock.elapsedRealtime()-begun)
        out.putInt("codexChunks",chunks.size)
        out.putBoolean("codexTextOnly",true)

        val second=SolCodexPlanner(app,synthetic={messages,emit ->
            check(messages.any {"上一轮结论" in it.content && "继续说明" in it.content})
            emit("连续对话通过")
            "连续对话通过"
        })
        check(second.run("继续说明",listOf("assistant" to "上一轮结论"),false,{},{}).trim()=="连续对话通过")
        out.putBoolean("codexHistory",true)

        coroutineScope {
            val entered=CompletableDeferred<Unit>()
            val sleeping=SolCodexPlanner(app,synthetic={ _,_-> entered.complete(Unit);awaitCancellation() })
            val job=launch { sleeping.run("合成取消测试",emptyList(),false,{}, {}) }
            withTimeout(30000){entered.await()}
            val start=SystemClock.elapsedRealtime()
            withTimeout(5000){job.cancelAndJoin()}
            out.putLong("codexCancelMs",SystemClock.elapsedRealtime()-start)
        }
        val deadline=SolCodexPlanner(app,synthetic={_,_->awaitCancellation()},timeoutMs=1000)
        val timed=runCatching {deadline.run("合成超时测试",emptyList(),false,{},{})}.exceptionOrNull()
        check(timed is TimeoutCancellationException)
        out.putBoolean("codexTimeout",true)
        val residue=java.io.File(app.noBackupFilesDir,"codex-planner").walkTopDown().filter {it.isFile}.toList()
        check(residue.isEmpty()) {"Temporary session files were not removed"}
        out.putBoolean("codexCleaned",true)
        return out
    }
}
