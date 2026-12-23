package ai.sol.next

import android.os.Bundle
import android.os.SystemClock
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import java.io.File

/** Local synthetic fixture. Never run on a user's package or send a request to a provider. */
internal object ExecutionIntegrityProbe {
    suspend fun run(app: SolNextApp, result: Bundle) = coroutineScope {
        check(app.packageName == "ai.sol.next.coretest" && !app.hasConfiguredModelApi())
        val env = app.termuxEnv
        check(env.ensureBootstrapped().hasBash)
        suspend fun cli(command: String, code: Int) {
            val text = "$ $command"
            val receipt = async(start = CoroutineStart.UNDISPATCHED) { app.session.turnOutcomes.first { it.intent == text } }
            val callback = CompletableDeferred<String?>()
            app.session.converse(text = text, chatOnlyMode = true, onFinished = { _, error -> callback.complete(error) })
            val terminal = withTimeout(15000) { receipt.await() }
            val stored = app.conversations.activeThread().turns.first { it.id == terminal.turnId }
            check(stored.exitCode == code) { "expected $code, persisted ${stored.exitCode}" }
            check(stored.taskState == if (code == 0) "verified" else "failed")
            check(terminal.succeeded == (code == 0))
            check((withTimeout(2000) { callback.await() } == null) == (code == 0))
            check(terminal.reply.contains("_exit=$code "))
            result.putString("exit$code", stored.taskState)
        }
        cli("false", 1)
        cli("printf 7081", 0)
        val marker = File(app.cacheDir, "sol-${System.nanoTime()}.txt")
        val sleepProbe = env.execCommand("sleep 0.1", timeoutMs = 2000)
        result.putInt("sleepCode", sleepProbe.exitCode)
        result.putString("selectedShell", env.resolvePreferredShell().name)
        check(sleepProbe.ok && sleepProbe.elapsedMs >= 90)
        val silent = env.execCommand("sleep 3", timeoutMs = 1000)
        result.putLong("silentMs", silent.elapsedMs)
        check(silent.timedOut && silent.exitCode == 124 && silent.stdout.isEmpty() && silent.elapsedMs in 900..1900)
        val child = "(sleep 2 && echo stale > '${marker.absolutePath}') & echo ready; wait"
        val control = env.execCommand(child.replace("sleep 2 ", "sleep 0.2 "), timeoutMs = 2000)
        check(control.ok && marker.readText().trim() == "stale" && marker.delete())
        result.putBoolean("markerControl", true)
        val start = SystemClock.elapsedRealtime()
        val timeout = env.execCommand(child, timeoutMs = 1000)
        val elapsed = SystemClock.elapsedRealtime() - start
        result.putString("timeoutTrace", "code=${timeout.exitCode},timedOut=${timeout.timedOut},ms=$elapsed,ready=${timeout.stdout == "ready"},outLength=${timeout.stdout.length},errLength=${timeout.stderr.length}")
        check(timeout.timedOut && timeout.exitCode == 124 && !timeout.ok && timeout.stdout == "ready")
        check(elapsed in 900..1900) { "timeout elapsed=$elapsed" }
        result.putLong("timeoutMs", elapsed)
        val ready = CompletableDeferred<Unit>()
        val job = launch { env.execCommand(child, timeoutMs = 9000) { if (it == "ready") ready.complete(Unit) } }
        withTimeout(3000) { ready.await() }
        check(job.isActive)
        withTimeout(1500) { job.cancelAndJoin() }
        check(job.isCancelled)
        val stress = env.execCommand("head -c 250000 /dev/zero >&2; echo drained", timeoutMs = 5000)
        result.putString("drainTrace", "code=${stress.exitCode},outLength=${stress.stdout.length},errLength=${stress.stderr.length}")
        check(stress.ok && stress.stdout == "drained" && stress.stderr.length <= 48000 && "已截断" in stress.stderr)
        result.putBoolean("boundedStderr", true)
        delay(2400)
        check(!marker.exists()) { "a child survived cancellation or timeout" }
        result.putBoolean("childrenStopped", true)
        withContext(Dispatchers.Main) {
            val field = ai.sol.next.canvas.orbit.LongComposerEditText(app)
            val draft = "long input 长文本".repeat(8000)
            val connection = checkNotNull(field.onCreateInputConnection(android.view.inputmethod.EditorInfo()))
            check(connection.commitText(draft, 1))
            check(field.text.toString() == draft)
            result.putInt("draftChars", draft.length)
        }
    }
}
