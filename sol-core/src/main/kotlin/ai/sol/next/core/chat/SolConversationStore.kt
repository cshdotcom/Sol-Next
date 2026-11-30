/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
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
    private val _threads = MutableStateFlow<List<ConversationThread>>(emptyList())
    val threads: StateFlow<List<ConversationThread>> = _threads.asStateFlow()

    private val _activeThreadId = MutableStateFlow("")
    val activeThreadId: StateFlow<String> = _activeThreadId.asStateFlow()

    init {
        loadOrCreate()
    }

    fun activeThread(): ConversationThread = synchronized(lock) {
        val list = _threads.value
        val cur = list.firstOrNull { it.id == _activeThreadId.value } ?: list.firstOrNull()
        cur ?: createThreadLocked()
    }

    fun createNewThread(): ConversationThread = synchronized(lock) {
        val existingEmpty = _threads.value.firstOrNull { it.turns.isEmpty() }
        if (existingEmpty != null) {
            _activeThreadId.value = existingEmpty.id
            saveLocked()
            return existingEmpty
        }
        createThreadLocked()
    }

    fun selectThread(id: String) = synchronized(lock) {
        if (_threads.value.any { it.id == id }) {
            _activeThreadId.value = id
            saveLocked()
        }
    }

    fun deleteThread(id: String) = synchronized(lock) {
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
        saveLocked()
    }

    fun upsertTurn(threadId: String, turn: PersistedTurn) = synchronized(lock) {
        val now = System.currentTimeMillis()
        val sorted = _threads.value.map { th ->
            if (th.id != threadId) th
            else {
                val idx = th.turns.indexOfFirst { it.id == turn.id }
                val nextTurns = if (idx >= 0) {
                    th.turns.toMutableList().apply { this[idx] = turn }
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
        saveLocked()
    }

    private fun createThreadLocked(): ConversationThread {
        val fresh = freshThread()
        _threads.value = listOf(fresh) + _threads.value.take(MAX_THREADS - 1)
        _activeThreadId.value = fresh.id
        saveLocked()
        return fresh
    }

    private fun freshThread(): ConversationThread = ConversationThread(
        id = UUID.randomUUID().toString().take(12),
        title = "新对话",
        updatedAtMs = System.currentTimeMillis(),
        turns = emptyList(),
    )

    private fun loadOrCreate() = synchronized(lock) {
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
                saveLocked()
            }
        } else {
            if (storeFile.isFile && storeFile.length() > 0L && primaryParsed == null) {
                quarantineCorruptFile(storeFile)
            }
            val fresh = freshThread()
            _threads.value = listOf(fresh)
            _activeThreadId.value = fresh.id
            saveLocked()
        }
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

    private fun saveLocked() {
        runCatching {
            storeFile.parentFile?.mkdirs()
            val env = StoreEnvelope(activeId = _activeThreadId.value, threads = _threads.value)
            val payload = json.encodeToString(env).toByteArray(Charsets.UTF_8)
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
        }
    }

    companion object {
        private const val MAX_THREADS = 60
        private const val MAX_TURNS_PER_THREAD = 120
    }
}
