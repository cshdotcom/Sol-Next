package ai.sol.next.bg

import ai.sol.next.SolNextApp
import ai.sol.next.core.graph.LiveSteerBus
import ai.sol.next.core.graph.ExecutionPolicy
import ai.sol.next.core.graph.ResumePlan
import ai.sol.next.core.graph.SolTeamJournal
import ai.sol.next.core.graph.TeamEntry
import ai.sol.next.personal.SolLocalCipher
import java.io.File
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Single writer. Model callbacks only update immutable snapshots and signal a conflated channel. */
class TeamMemory(private val app: SolNextApp, scope: CoroutineScope, storageName: String = "team-v1.bin") {
    private val vault = SolLocalCipher("sol_team_memory_v1")
    private val file = File(app.noBackupFilesDir, storageName)
    private val ready=CompletableDeferred<Unit>()
    private val _entries = MutableStateFlow<List<TeamEntry>>(emptyList())
    val entries = _entries.asStateFlow()
    val storageError = MutableStateFlow(false)
    private val dirty = Channel<Unit>(Channel.CONFLATED)
    private var cleared = false
    private val live = mutableSetOf<String>()

    init {
        scope.launch {
            val loaded = runCatching {
                if (file.exists()) Json.decodeFromString<List<TeamEntry>>(vault.decrypt(file.readBytes()).decodeToString())
                else emptyList()
            }.onFailure { storageError.value = true }
            val disk = loaded.getOrDefault(emptyList())
            synchronized(this@TeamMemory) {
                if (!cleared) {
                    val now = System.currentTimeMillis()
                    _entries.value = (_entries.value + disk.filter { now - it.at in 0..SolTeamJournal.TTL }
                        .map { if (it.state == "running") it.copy(state = "interrupted") else it })
                        .distinctBy { it.batch to it.worker }.take(48)
                    if (disk.isNotEmpty()) dirty.trySend(Unit)
                }
            }
            ready.complete(Unit)
            for (signal in dirty) {
                delay(180)
                // A temporarily locked keystore must never cause an unreadable journal to be replaced.
                if (loaded.isFailure && !synchronized(this@TeamMemory) { cleared }) continue
                val snapshot = entries.value
                storageError.value = runCatching {
                    if (snapshot.isEmpty()) check(!file.exists() || file.delete())
                    else SolLocalCipher.writeBytesAtomically(file, vault.encrypt(Json.encodeToString(snapshot).encodeToByteArray()))
                }.isFailure
            }
        }
    }

    suspend fun pending(thread:String):List<TeamEntry> {
        ready.await()
        val scope=scopeId(thread)
        val now=System.currentTimeMillis()
        val last=entries.value.filter { it.thread==scope && now-it.at in 0..SolTeamJournal.TTL }
            .groupBy { it.batch }.values.firstOrNull { it.size>=2 } ?: return emptyList()
        return ResumePlan.recover(last,scope,last.map { it.goal },now)
    }

    fun relevant(thread:String,goal:String):String {
        if(!ExecutionPolicy.useHistory(goal)) return ""
        return SolTeamJournal.recall(entries.value,scopeId(thread),"",goal,System.currentTimeMillis())
    }

    @Synchronized fun clear() {
        cleared = true
        live.clear()
        _entries.value = emptyList()
        dirty.trySend(Unit)
    }

    @Synchronized internal fun retire(entry: TeamEntry) {
        _entries.value = _entries.value.filterNot { it.batch == entry.batch && it.worker == entry.worker }
        dirty.trySend(Unit)
    }

    @Synchronized internal fun register(entry: TeamEntry) {
        if (entry.goal.isBlank() || entry.goal.startsWith("独立虚拟屏") || entry.goal == "待命") return
        live.add(entry.batch + entry.worker)
        update(entry)
    }

    @Synchronized internal fun update(entry: TeamEntry) {
        val key = entry.batch + entry.worker
        if (key !in live) return
        if (entry.state != "running") live.remove(key)
        _entries.value = SolTeamJournal.merge(_entries.value, entry)
        dirty.trySend(Unit)
    }

    fun scopeId(thread: String): String = app.auth.account.value?.uid.orEmpty() + "/" + thread

    internal fun group(parent: LiveSteerBus? = null, thread: String = app.conversations.activeThread().id) =
        TeamGroup(this, scopeId(thread), parent)
}

internal data class AppBinding(val pkg:String, val upstream:String)

internal class TeamGroup(val memory: TeamMemory, val thread: String, val parent: LiveSteerBus?,
                         val id: String = UUID.randomUUID().toString()) {
    var independent = true
    val facts = java.util.concurrent.ConcurrentHashMap<String, String>()
    val bindings=java.util.concurrent.ConcurrentHashMap<String, AppBinding>()
    var lookup: ai.sol.next.core.graph.SharedLookup? = null
    var sharedAnswer: Deferred<String?>? = null
}

/** Only exists for one task. No session, reasoning, or account state is persisted in a receipt. */
internal class SlotRequestContext(private val owner: String, selected: String?, fallback: String,
                                  val scheduledPackage: String? = null,
                                  val automatic: Boolean = scheduledPackage != null,
                                  val allowParallel: Boolean = false,
                                  val plan: ai.sol.next.bridge.CliScreenPlan? = null,
                                  val cli: ai.sol.next.bridge.MobileScreenSteps? = null) {
    val effort = normalize(selected) ?: normalize(fallback) ?: "low"

    private fun normalize(raw: String?) = when (val clean = raw?.trim()?.lowercase()) {
        "off", "disabled", "0" -> "none"
        "none", "minimal", "low", "medium", "high", "max" -> clean
        "xhigh" -> "max"
        else -> null
    }

    fun matches(uid: String?, signedInAt: Long?) = !uid.isNullOrBlank() && signedInAt != null &&
        owner == "$uid@$signedInAt"
}

internal class TeamWorker(val group: TeamGroup, val id: String, goal: String, resume: TeamEntry? = null,
                          mobileDispatch: Boolean = false, val request: SlotRequestContext? = null) {
    val controlId = UUID.randomUUID().toString()
    val resumed = resume != null
    val bus = LiveSteerBus(goal)
    val mobileGuidance = if (mobileDispatch && request?.scheduledPackage == null) MobileSlotGuidance(bus) else null
    private var consumed = 0
    @Volatile var record = TeamEntry(group.thread, group.id, resume?.worker ?: id,
        SolTeamJournal.clean(goal, 600).takeIf { goal.length <= 600 }.orEmpty(),
        System.currentTimeMillis(), notes = resume?.notes.orEmpty(), corrections = resume?.corrections.orEmpty(),
        progress = resume?.progress.orEmpty(), step = resume?.step ?: 0, independent = group.independent)
        private set
    init {
        if (request?.scheduledPackage == null) group.memory.register(record)
        resume?.corrections?.forEach { bus.enqueue(it) }
    }

    @Synchronized fun bindSubject(resolved:String) {
        if(record.state=="running") save(record.copy(goal=SolTeamJournal.clean(resolved,600)))
    }

    @Synchronized fun sync() {
        val parent = group.parent ?: return
        if ((parent.latestDirective()?.seq ?: 0) <= consumed) return
        val all = parent.allDirectivesSnapshot()
        all.filter { it.seq > consumed }.forEach { steer(it.text); consumed = it.seq }
    }

    @Synchronized fun steer(text: String): Boolean {
        if (record.state != "running") return false
        val accepted = mobileGuidance?.offer(text) ?: (bus.enqueue(text) != null)
        if (!accepted) return false
        val safe = SolTeamJournal.clean(text, 300)
        save(record.copy(independent = false, corrections =
            if (safe.isBlank()) record.corrections else (record.corrections + safe).takeLast(6)))
        return true
    }

    @Synchronized fun note(key: String, value: String) {
        val k = SolTeamJournal.clean(key, 48)
        val v = SolTeamJournal.clean(value, 200)
        if (k.isNotBlank() && v.isNotBlank()) save(record.copy(notes =
            ((record.notes - k) + (k to v)).entries.toList().takeLast(8).associate { it.toPair() }))
    }

    @Synchronized fun step(tool: String) {
        if (record.state != "running") return
        save(record.copy(step = record.step + 1, progress = SolTeamJournal.clean(tool, 60),
            independent = record.independent && !ExecutionPolicy.external(tool) &&
                !tool.startsWith("ui_tap") && !tool.startsWith("ui_input")))
    }

    @Synchronized fun finish(state: String, summary: String) {
        if (record.state != "running") return
        val result = SolTeamJournal.clean(summary, 480)
        if (state == "done" && result.isNotBlank() && record.goal.isNotBlank()) {
            group.facts[id] = record.goal.take(60) + " → " + result.take(190)
        }
        save(record.copy(state = state, result = result))
    }

    private fun save(next: TeamEntry) {
        record = next.copy(at = System.currentTimeMillis())
        group.memory.update(record)
    }

    fun history() = if (ExecutionPolicy.useHistory(record.goal))
        SolTeamJournal.recall(group.memory.entries.value, group.thread, group.id, record.goal, System.currentTimeMillis())
    else ""

    fun peers() = group.facts.entries.filter { it.key != id }.sortedBy { it.key }
        .joinToString("\n") { "同组已核验结果 " + it.key + "：" + it.value }
}
