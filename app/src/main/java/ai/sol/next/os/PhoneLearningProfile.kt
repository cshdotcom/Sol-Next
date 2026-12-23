package ai.sol.next.os

import ai.sol.next.core.agent.AppEntryMemory
import ai.sol.next.core.agent.LocalActionRanker
import ai.sol.next.core.frontier.SolWorldModelEngine
import ai.sol.next.personal.SolLocalCipher
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** One writer per account. A rapid A → B → A switch waits for the retired writer before loading. */
internal class PhoneLearningProfile(
    dir: File, id: String, scope: CoroutineScope, previous: Job? = null,
) {
    private val vault = SolLocalCipher("sol_local_actions_v1")
    private val actions = File(dir, "local-actions-$id.bin")
    private val entriesFile = File(dir, "local-entries-$id.bin")
    private val graph = File(dir, "local-graph-$id.bin")
    private val dirty = Channel<Unit>(Channel.CONFLATED)
    private val io = Mutex()
    val error = MutableStateFlow<String?>(null)
    @Volatile private var readable = true
    @Volatile var ranker = LocalActionRanker { dirty.trySend(Unit) }
        private set
    @Volatile var entries = AppEntryMemory { dirty.trySend(Unit) }
        private set
    val model = SolWorldModelEngine { dirty.trySend(Unit) }
    val enabled get() = readable && model.snapshot.value.enabled

    private fun read(file: File) = vault.decrypt(file.readBytes()).decodeToString()
    private fun write(file: File, data: String) =
        SolLocalCipher.writeBytesAtomically(file, vault.encrypt(data.encodeToByteArray()))

    val ready = scope.async(Dispatchers.IO) {
        previous?.join()
        try {
            if (graph.isFile) model.restore(read(graph))
            if (actions.isFile) ranker.restore(Json.decodeFromString(read(actions)))
            if (entriesFile.isFile) entries.restore(Json.decodeFromString(read(entriesFile)))
        } catch (_: Exception) {
            // Do not overwrite a temporarily unreadable vault with an empty profile.
            readable = false
            model.setEnabled(false)
            error.value = "未能读取本机经验，学习已暂停。请稍后重启重试，或清空后重新学习。"
        }
    }

    val writer = scope.launch(Dispatchers.IO) {
        ready.await()
        for (event in dirty) {
            delay(400)
            while (dirty.tryReceive().isSuccess) Unit
            io.withLock { save() }
        }
    }
    fun retire() { dirty.close() }

    private fun save(): Boolean {
        if (!readable) return false
        return try {
            write(graph, model.encode())
            write(actions, Json.encodeToString(ranker.export()))
            write(entriesFile, Json.encodeToString(entries.export()))
            error.value = null
            true
        } catch (_: Exception) {
            error.value = "本机经验未能保存，请稍后重试。"
            false
        }
    }

    /** Replace both references so old tasks can never repopulate cleared or paused memory. */
    suspend fun configure(enable: Boolean?, clear: Boolean): Boolean = withContext(Dispatchers.IO) {
        ready.await()
        io.withLock {
            if (!readable && !clear) return@withLock false
            val oldRanker = ranker
            val oldEntries = entries
            ranker = LocalActionRanker { dirty.trySend(Unit) }.apply { if (!clear) restore(oldRanker.export()) }
            entries = AppEntryMemory { dirty.trySend(Unit) }.apply { if (!clear) restore(oldEntries.export()) }
            if (clear) {
                model.clear()
                readable = true
            }
            if (enable != null) model.setEnabled(enable)
            save()
        }
    }
}
