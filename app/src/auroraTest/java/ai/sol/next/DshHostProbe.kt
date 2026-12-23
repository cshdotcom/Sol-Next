package ai.sol.next

import ai.sol.dsh.LocalDshHost
import ai.sol.next.dsh.*
import kotlinx.serialization.json.*
import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import kotlinx.coroutines.*

/** Component check only. Does not issue phone actions or invoke a model. */
class DshHostProbe : Instrumentation() {
    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        start()
    }
    override fun onStart() {
        val result = Bundle()
        val check = runCatching {
            check(targetContext.packageName == "ai.sol.next.aurora")
            val host = LocalDshHost.get(targetContext.applicationContext)
            check(host.status().phase == "stopped")
            runBlocking {
                try {
                    host.start()
                    withTimeout(240000) {
                        while (host.status().phase in setOf("installing","starting")) delay(250)
                    }
                    result.putString("started", host.status().phase)
                    check(host.status().phase == "running")
                    DshClient(checkNotNull(host.status().baseUrl),checkNotNull(host.credential())).use {
                        result.putInt("sessions", it.sessions())
                        val before = it.models()
                        result.putInt("models", before.lineSequence().count(String::isNotEmpty))
                        val marker = "SOL_" + java.util.UUID.randomUUID()
                        DshModelRelay { body, send ->
                            check(dshMessages(body).any { m -> m.role == "user" && m.content.contains("probe") })
                            send(buildJsonObject { put("content",marker) })
                        }.use { relay ->
                            val text = withTimeout(60000) { it.run("probe",relay=relay) }
                            check(text.trim()==marker)
                            result.putBoolean("syntheticRoundtrip",true)
                        }
                        val sample = "CSV_" + java.util.UUID.randomUUID()
                        val tools = DshTools(attachment = "column\n$sample", approve = { name, _ -> name == "sol_read_file" })
                        dshToolRelay(tools) { messages, schemas, _ ->
                            when {
                                schemas.isEmpty() -> DshReply("Fixture")
                                messages.last().role == "tool" -> {
                                    check(sample in messages.last().content)
                                    DshReply(sample)
                                }
                                else -> DshReply(calls=listOf(ai.sol.next.core.net.SolMeshClient.ToolCall(
                                    id="call_fixture", name="sol_read_file", argumentsJson="""{"name":"attachment.txt"}"""
                                )))
                            }
                        }.use { relay ->
                            check(withTimeout(60000) { it.run("Read fixture", relay=relay) }.trim()==sample)
                            result.putBoolean("attachmentToolRoundtrip",true)
                        }
                        check(before == it.models())

                        result.putBoolean("providerRemoved",true)
                    }
                } finally {
                    host.stop()
                    withTimeout(30000) { while (host.status().phase == "stopping") delay(200) }
                    result.putString("stopped",host.status().phase)
                    check(host.status().phase == "stopped" && host.credential() == null)
                }
            }
        }
        check.exceptionOrNull()?.let {
            result.putString("failure", it.javaClass.simpleName + " " + it.stackTrace.firstOrNull())
        }
        finish(if (check.isSuccess) Activity.RESULT_OK else Activity.RESULT_CANCELED,result)
    }
}
