/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.core.chat

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

/**
 * Clean-slate persistent Multi-Conversation Store for Sol-Next.
 * Shared seamlessly between the main chat canvas and the system-wide floating companion capsule.
 */
class SolConversationStore(private val storeFile: File) {
    private val json = Json {
        prettyPrint = false
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    @Serializable
    data class PersistedMediaAttachment(
        val kind: String = "image", // image | video
        val fileId: String = "",
        val filePath: String = "",
        val title: String = "",
        val modelUsed: String = "",
        val locationGuide: String = "",
        val savedToGallery: Boolean = false,
        val prompt: String = "",
    )

    @Serializable
    data class PersistedTurn(
        val id: String,
        val intentText: String,
        val replyText: String = "",
        val routeInfo: String = "",
        val system0Fast: Boolean = false,
        val cacheHit: Boolean = false,
        val logs: List<String> = emptyList(),
        val visionHeadline: String? = null,
        val dualMindSummary: String? = null,
        val jccSummary: String? = null,
        val compiledSkill: String? = null,
        val totalMs: Long? = null,
        val errorMsg: String? = null,
        val createdAtMs: Long = System.currentTimeMillis(),
        val mediaAttachments: List<PersistedMediaAttachment> = emptyList(),
        /** Blank means pre-migration. Missing evidence is not a verified outcome. */
        val taskState:String="",
        val ownerKey:String="",
        val exitCode: Int? = null,
    )

    @Serializable
    data class ConversationThread(
        val id: String,
        val title: String,
        val updatedAtMs: Long,
        val turns: List<PersistedTurn> = emptyList(),
    )

    @Serializable
    private data class StoreEnvelope(
        val activeId: String = "",
        val threads: List<ConversationThread> = emptyList(),
    )

    private val lock = Any()
    private val ioLock = Any()
    private var writeSeq = 0L
    @Volatile
    private var persistedSeq = 0L
    private val _threads = MutableStateFlow<List<ConversationThread>>(emptyList())
    val threads: StateFlow<List<ConversationThread>> = _threads.asStateFlow()

    private val _activeThreadId = MutableStateFlow("")
    val activeThreadId: StateFlow<String> = _activeThreadId.asStateFlow()

    init {
        loadOrCreate()
    }

    fun activeThread(): ConversationThread {
        var pendingWrite: Pair<Long, ByteArray>? = null
        val thread = synchronized(lock) {
            val list = _threads.value
            val cur = list.firstOrNull { it.id == _activeThreadId.value } ?: list.firstOrNull()
            if (cur != null) {
                cur
            } else {
                val (fresh, snap) = createThreadLocked()
                pendingWrite = snap
                fresh
            }
        }
        pendingWrite?.let { (seq, payload) -> writeSnapshotToDisk(seq, payload) }
        return thread
    }

    fun createNewThread(): ConversationThread {
        var pendingWrite: Pair<Long, ByteArray>? = null
        val thread = synchronized(lock) {
            val existingEmpty = _threads.value.firstOrNull { it.turns.isEmpty() }
            if (existingEmpty != null) {
                _activeThreadId.value = existingEmpty.id
                pendingWrite = snapshotLocked()
                existingEmpty
            } else {
                val (fresh, snap) = createThreadLocked()
                pendingWrite = snap
                fresh
            }
        }
        pendingWrite?.let { (seq, payload) -> writeSnapshotToDisk(seq, payload) }
        return thread
    }

    fun selectThread(id: String) {
        val pendingWrite: Pair<Long, ByteArray>? = synchronized(lock) {
            if (_threads.value.any { it.id == id }) {
                _activeThreadId.value = id
                snapshotLocked()
            } else {
                null
            }
        }
        pendingWrite?.let { (seq, payload) -> writeSnapshotToDisk(seq, payload) }
    }

    fun deleteThread(id: String) {
        val pendingWrite = synchronized(lock) {
            val remaining = _threads.value.filterNot { it.id == id }
            if (remaining.isEmpty()) {
                val fresh = freshThread()
                _threads.value = listOf(fresh)
                _activeThreadId.value = fresh.id
            } else {
                _threads.value = remaining
                if (_activeThreadId.value == id) {
                    _activeThreadId.value = remaining.first().id
                }
            }
            snapshotLocked()
        }
        writeSnapshotToDisk(pendingWrite.first, pendingWrite.second)
    }

    fun upsertTurn(threadId: String, turn: PersistedTurn) {
        val pendingWrite = synchronized(lock) {
            val now = System.currentTimeMillis()
            val sorted = _threads.value.map { th ->
                if (th.id != threadId) th
                else {
                    val idx = th.turns.indexOfFirst { it.id == turn.id }
                    val nextTurns = if (idx >= 0) {
                        // Relative dates in the request belong to its first recorded day, even after midnight.
                        val before=th.turns[idx]
                        if(before.ownerKey.isNotEmpty() && before.ownerKey!=turn.ownerKey)return
                        th.turns.toMutableList().apply { this[idx] = turn.copy(createdAtMs=before.createdAtMs) }
                    } else {
                        (th.turns + turn).takeLast(MAX_TURNS_PER_THREAD)
                    }
                    val nextTitle = if (th.turns.isEmpty() || th.title == "新对话") {
                        turn.intentText.replace('\n', ' ').trim().take(20).ifEmpty { "新对话" }
                    } else {
                        th.title
                    }
                    th.copy(title = nextTitle, updatedAtMs = now, turns = nextTurns)
                }
            }.sortedByDescending { it.updatedAtMs }
            val trimmed = sorted.take(MAX_THREADS).toMutableList()
            val activeId = _activeThreadId.value
            if (activeId.isNotEmpty() && trimmed.none { it.id == activeId }) {
                sorted.firstOrNull { it.id == activeId }?.let { active ->
                    if (trimmed.isNotEmpty()) trimmed[trimmed.lastIndex] = active else trimmed.add(active)
                }
            }
            _threads.value = trimmed
            snapshotLocked()
        }
        writeSnapshotToDisk(pendingWrite.first, pendingWrite.second)
    }

    /**
     * Batch-imports external conversation threads in ONE single atomic disk write+rename,
     * preserving every thread's full explicit title (no 20-char truncation!).
     */
    fun importThreads(
        imported: List<ConversationThread>,
        selectFirstImported: Boolean = false,
    ): Int {
        val valid = imported.filter { it.turns.isNotEmpty() || it.title.isNotBlank() }
        if (valid.isEmpty()) return 0
        var importedCount = 0
        val pendingWrite = synchronized(lock) {
            val existing = _threads.value
            val usedIds = existing.map { it.id }.toHashSet()
            val normalizedNew = valid.map { th ->
                val rawId = th.id.trim().ifEmpty { UUID.randomUUID().toString().take(12) }
                val finalId = if (usedIds.add(rawId)) {
                    rawId
                } else {
                    var candidate: String
                    do {
                        candidate = UUID.randomUUID().toString().take(12)
                    } while (!usedIds.add(candidate))
                    candidate
                }
                val cleanTitle = th.title.replace('\n', ' ').trim().ifEmpty {
                    th.turns.firstOrNull()?.intentText?.replace('\n', ' ')?.trim()?.take(48)?.ifEmpty { "导入对话" } ?: "导入对话"
                }
                th.copy(
                    id = finalId,
                    title = cleanTitle,
                    turns = th.turns.takeLast(MAX_TURNS_PER_THREAD),
                )
            }
            importedCount = normalizedNew.size
            // Drop empty default placeholder threads if importing non-empty threads so they don't crowd the list
            val nonEmptyExisting = existing.filterNot { it.turns.isEmpty() && it.title == "新对话" }
            val merged = (normalizedNew + nonEmptyExisting)
                .sortedByDescending { it.updatedAtMs }
                .take(MAX_THREADS)
                .toMutableList()
            if (selectFirstImported && normalizedNew.isNotEmpty()) {
                val firstId = normalizedNew.first().id
                if (merged.none { it.id == firstId }) {
                    if (merged.isNotEmpty()) merged[merged.lastIndex] = normalizedNew.first() else merged.add(normalizedNew.first())
                }
                _activeThreadId.value = firstId
            } else if (_activeThreadId.value.isBlank() || merged.none { it.id == _activeThreadId.value }) {
                _activeThreadId.value = merged.first().id
            }
            _threads.value = merged
            snapshotLocked()
        }
        writeSnapshotToDisk(pendingWrite.first, pendingWrite.second)
        return importedCount
    }

    private fun createThreadLocked(): Pair<ConversationThread, Pair<Long, ByteArray>> {
        val fresh = freshThread()
        _threads.value = listOf(fresh) + _threads.value.take(MAX_THREADS - 1)
        _activeThreadId.value = fresh.id
        return fresh to snapshotLocked()
    }

    private fun freshThread(): ConversationThread = ConversationThread(
        id = UUID.randomUUID().toString().take(12),
        title = "新对话",
        updatedAtMs = System.currentTimeMillis(),
        turns = emptyList(),
    )

    private fun loadOrCreate() {
        val pendingWrite: Pair<Long, ByteArray>? = synchronized(lock) {
            val bakFile = File(storeFile.parentFile, "${storeFile.name}.bak")
            val tmpFile = File(storeFile.parentFile, "${storeFile.name}.tmp")
            val primaryParsed = parseEnvelope(storeFile)
            val loaded = primaryParsed ?: parseEnvelope(bakFile) ?: parseEnvelope(tmpFile)

            if (loaded != null && loaded.threads.isNotEmpty()) {
                _threads.value = loaded.threads.sortedByDescending { it.updatedAtMs }.take(MAX_THREADS)
                _activeThreadId.value = loaded.activeId.takeIf { id -> _threads.value.any { it.id == id } }
                    ?: _threads.value.first().id
                if (primaryParsed == null) {
                    // Heal corrupted primary store from recovered .bak/.tmp immediately
                    quarantineCorruptFile(storeFile)
                    snapshotLocked()
                } else {
                    null
                }
            } else {
                if (storeFile.isFile && storeFile.length() > 0L && primaryParsed == null) {
                    quarantineCorruptFile(storeFile)
                }
                val fresh = freshThread()
                _threads.value = listOf(fresh)
                _activeThreadId.value = fresh.id
                snapshotLocked()
            }
        }
        pendingWrite?.let { (seq, payload) -> writeSnapshotToDisk(seq, payload) }
    }

    private fun parseEnvelope(file: File): StoreEnvelope? {
        if (!file.isFile || file.length() <= 0L) return null
        return runCatching {
            json.decodeFromString<StoreEnvelope>(file.readText(Charsets.UTF_8))
        }.getOrNull()
    }

    private fun quarantineCorruptFile(file: File) {
        runCatching {
            if (!file.isFile) return
            val corrupt = File(file.parentFile, "${file.name}.corrupt")
            Files.copy(file.toPath(), corrupt.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun snapshotLocked(): Pair<Long, ByteArray> {
        val seq = ++writeSeq
        val env = StoreEnvelope(activeId = _activeThreadId.value, threads = _threads.value)
        val payload = json.encodeToString(env).toByteArray(Charsets.UTF_8)
        return seq to payload
    }

    private fun writeSnapshotToDisk(seq: Long, payload: ByteArray) {
        synchronized(ioLock) {
            if (seq <= persistedSeq) return
            runCatching {
                storeFile.parentFile?.mkdirs()
                val tmp = File(storeFile.parentFile, "${storeFile.name}.tmp")
                val bak = File(storeFile.parentFile, "${storeFile.name}.bak")
                FileOutputStream(tmp).use { fos ->
                    fos.write(payload)
                    fos.flush()
                    runCatching { fos.fd.sync() }
                }
                if (storeFile.isFile && storeFile.length() > 2L) {
                    runCatching {
                        Files.copy(storeFile.toPath(), bak.toPath(), StandardCopyOption.REPLACE_EXISTING)
                    }
                }
                val moved = runCatching {
                    Files.move(tmp.toPath(), storeFile.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                    true
                }.getOrElse {
                    runCatching {
                        Files.move(tmp.toPath(), storeFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
                        true
                    }.getOrDefault(false)
                }
                if (!moved && !tmp.renameTo(storeFile)) {
                    storeFile.writeBytes(payload)
                    tmp.delete()
                }
                persistedSeq = seq
            }
        }
    }

    companion object {
        private const val MAX_THREADS = 60
        private const val MAX_TURNS_PER_THREAD = 120
    }
}
