/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.calls

import ai.sol.next.core.net.SolMeshClient
import ai.sol.next.personal.SolLocalCipher
import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import java.io.File
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

@Serializable
data class CallTranscriptLine(val role: String, val text: String) {
    override fun toString(): String = "CallTranscriptLine(role=$role)"
}

@Serializable
data class CallSummary(
    val purpose: String? = null,
    val highlights: List<String> = emptyList(),
    val conclusion: String? = null,
    val uncertainties: List<String> = emptyList(),
    val actions: List<String> = emptyList(),
)

@Serializable
enum class SummaryStatus { NOT_REQUESTED, PENDING, READY, FAILED }

@Serializable
data class CallRecord(
    val id: String,
    val number: String?,
    val direction: CallDirection,
    val startedAtMs: Long,
    val endedAtMs: Long,
    val result: String,
    val transcript: List<CallTranscriptLine>,
    val handled: Boolean = false,
    val task: CallTaskBrief? = null,
    val audioReport: CallAudioReport? = null,
    val summary: CallSummary? = null,
    val summaryStatus: SummaryStatus = SummaryStatus.NOT_REQUESTED,
)

class SolCallHistory(context: Context) {
    private val app = context.applicationContext
    private val cipher = SolLocalCipher("sol-next-call-history-aes")
    private val file = File(File(app.filesDir, "calls"), "call-history-v1.enc")
    private val backupFile = File(File(app.filesDir, "calls"), "call-history-v1.enc.bak")
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val lock = Mutex()

    private val _state = MutableStateFlow<List<CallRecord>>(emptyList())
    val state: StateFlow<List<CallRecord>> = _state.asStateFlow()
    private var loaded = false
    private var loadFailed = false

    suspend fun load() = withContext(Dispatchers.IO) {
        lock.withLock { readOnce() }
    }

    suspend fun append(record: CallRecord) = withContext(Dispatchers.IO) {
        lock.withLock {
            val diskReady = readOnce()
            val next = (listOf(record) + _state.value.filterNot { it.id == record.id }).take(MAX_CALLS)
            _state.value = next
            if (diskReady) {
                persist(next)
            }
        }
    }

    suspend fun setSummary(id: String, summary: CallSummary?, status: SummaryStatus) = withContext(Dispatchers.IO) {
        lock.withLock {
            val diskReady = readOnce()
            val next = _state.value.map { if (it.id == id) it.copy(summary = summary, summaryStatus = status) else it }
            _state.value = next
            if (diskReady) {
                persist(next)
            }
        }
    }

    suspend fun delete(id: String) = withContext(Dispatchers.IO) {
        lock.withLock {
            val diskReady = readOnce()
            val next = _state.value.filterNot { it.id == id }
            _state.value = next
            if (diskReady) {
                persist(next)
            }
        }
    }

    suspend fun clear() = withContext(Dispatchers.IO) {
        lock.withLock {
            _state.value = emptyList()
            runCatching { file.delete() }
            runCatching { backupFile.delete() }
            runCatching { File(file.parentFile, "${file.name}.tmp").delete() }
            loaded = true
            loadFailed = false
        }
    }

    private fun readOnce(): Boolean {
        if (loaded) return true
        return when (
            val outcome = readWithBackupFallbackOutcome(file, backupFile, MAX_ENCODED_BYTES) { raw ->
                val plain = cipher.decrypt(raw)
                try {
                    json.decodeFromString<List<CallRecord>>(plain.toString(Charsets.UTF_8))
                } finally {
                    plain.fill(0)
                }
            }
        ) {
            is ReadOutcome.Loaded -> {
                _state.value = (_state.value + outcome.items).distinctBy { it.id }.take(MAX_CALLS)
                loaded = true
                loadFailed = false
                true
            }
            ReadOutcome.Absent -> {
                loaded = true
                loadFailed = false
                true
            }
            ReadOutcome.Failed -> {
                // Non-empty history file(s) exist on disk, but decrypt/parse failed (e.g. transient KeyStore lock).
                // Keep loaded=false so subsequent calls retry, and NEVER overwrite/wipe disk history + backup!
                loadFailed = true
                false
            }
        }
    }

    private fun persist(records: List<CallRecord>) {
        if (!loaded || loadFailed) return
        runCatching {
            file.parentFile?.mkdirs()
            if (records.isEmpty()) {
                file.delete()
                backupFile.delete()
                return@runCatching
            }
            var trimmed = records
            var enc: ByteArray? = null
            while (trimmed.isNotEmpty()) {
                val bytes = json.encodeToString(trimmed).toByteArray(Charsets.UTF_8)
                val encrypted = try {
                    cipher.encrypt(bytes)
                } finally {
                    bytes.fill(0)
                }
                if (encrypted.size <= MAX_ENCODED_BYTES) {
                    enc = encrypted
                    break
                }
                trimmed = if (trimmed.size > 1) {
                    trimmed.dropLast(1)
                } else {
                    val only = trimmed.first()
                    if (only.transcript.isEmpty()) break
                    listOf(only.copy(transcript = only.transcript.takeLast(only.transcript.size / 2)))
                }
            }
            val payload = enc ?: return@runCatching
            atomicWriteWithBackup(file, backupFile, payload)
        }
    }

    companion object {
        const val MAX_CALLS = 50
        const val MAX_LINES = 128
        const val MAX_LINE_LENGTH = 600
        private const val MAX_ENCODED_BYTES = 16_000_000L

        /**
         * Crash-safe atomic persistence with fsync + `.bak` shadow copy.
         * Pure-JVM testable without Android KeyStore or Context.
         */
        internal fun atomicWriteWithBackup(target: File, backup: File, payload: ByteArray): Boolean {
            target.parentFile?.mkdirs()
            val tmp = File(target.parentFile, "${target.name}.tmp")
            return try {
                FileOutputStream(tmp).use { out ->
                    out.write(payload)
                    out.fd.sync()
                }
                if (target.isFile && target.length() > 0L) {
                    runCatching {
                        val bakTmp = File(backup.parentFile, "${backup.name}.tmp")
                        FileOutputStream(bakTmp).use { out ->
                            out.write(target.readBytes())
                            out.fd.sync()
                        }
                        moveReplacing(bakTmp, backup)
                    }
                }
                moveReplacing(tmp, target)
                true
            } catch (_: Exception) {
                false
            } finally {
                if (tmp.exists()) runCatching { tmp.delete() }
            }
        }

        internal sealed interface ReadOutcome<out T> {
            data object Absent : ReadOutcome<Nothing>
            data class Loaded<T>(val items: List<T>) : ReadOutcome<T>
            data object Failed : ReadOutcome<Nothing>
        }

        internal fun <T> readWithBackupFallbackOutcome(
            target: File,
            backup: File,
            maxBytes: Long = MAX_ENCODED_BYTES,
            decode: (ByteArray) -> List<T>,
        ): ReadOutcome<T> {
            var sawNonEmptyFile = false
            for (candidate in listOf(target, backup)) {
                if (!candidate.isFile) continue
                val len = candidate.length()
                if (len <= 0L) continue
                sawNonEmptyFile = true
                if (len > maxBytes) continue
                val parsed = runCatching { decode(candidate.readBytes()) }.getOrNull()
                if (parsed != null) return ReadOutcome.Loaded(parsed)
            }
            return if (sawNonEmptyFile) ReadOutcome.Failed else ReadOutcome.Absent
        }

        internal fun <T> readWithBackupFallback(
            target: File,
            backup: File,
            maxBytes: Long = MAX_ENCODED_BYTES,
            decode: (ByteArray) -> List<T>,
        ): List<T> = when (val out = readWithBackupFallbackOutcome(target, backup, maxBytes, decode)) {
            is ReadOutcome.Loaded -> out.items
            ReadOutcome.Absent, ReadOutcome.Failed -> emptyList()
        }

        private fun moveReplacing(src: File, dst: File) {
            try {
                Files.move(
                    src.toPath(),
                    dst.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(src.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        }
    }
}

/** Generates concise structured post-call summaries via Sol Next's DeepSeek-Flash mesh client. */
internal object SolCallSummaryGenerator {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    suspend fun summarize(mesh: SolMeshClient, record: CallRecord): CallSummary? {
        if (record.transcript.isEmpty()) return null
        val transcriptText = record.transcript.take(60).joinToString("\n") { line ->
            val who = if (line.role == "assistant") "AI助手" else "对方"
            "$who：${line.text.take(240)}"
        }
        val taskSection = record.task?.let { t ->
            "\n原定拨打目标：${t.goal}\n" +
                if (t.questions.isNotEmpty()) "必问事项：${t.questions.joinToString("；")}\n" else ""
        }.orEmpty()
        val prompt = """
请根据下面这通实时电话的对话转写，严格输出一个 JSON 对象（不要输出 Markdown 代码块或多余解释），字段如下：
{
  "purpose": "通话目的（简短一句）",
  "highlights": ["要点1", "要点2"],
  "conclusion": "当前结论或对方的明确答复",
  "uncertainties": ["未确认或存疑事项（若无则空数组）"],
  "actions": ["建议机主后续跟进的事项（若无则空数组）"]
}
规则：只基于转写事实总结，不得编造；严禁输出验证码或密码。
$taskSection
通话方向：${if (record.direction == CallDirection.INCOMING) "来电代接" else "AI 拨出"}
通话结果：${record.result}
通话转写：
$transcriptText
        """.trimIndent()

        val completion = runCatching {
            mesh.streamChat(
                modelAlias = SolMeshClient.DEFAULT_MODEL,
                messages = listOf(
                    SolMeshClient.ChatMessage("system", "你是严谨的电话摘要助手，只输出合法 JSON。"),
                    SolMeshClient.ChatMessage("user", prompt),
                ),
                taskHint = "call_summary",
                reasoningEffort = "low",
            )
        }.getOrNull() ?: return null

        val raw = completion.text.trim()
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()
        val jsonCandidate = run {
            val start = raw.indexOf('{')
            val end = raw.lastIndexOf('}')
            if (start >= 0 && end > start) raw.substring(start, end + 1) else raw
        }
        val obj = runCatching { json.parseToJsonElement(jsonCandidate).jsonObject }.getOrNull() ?: return CallSummary(
            conclusion = raw.take(240).ifBlank { null },
        )
        return CallSummary(
            purpose = obj.str("purpose"),
            highlights = obj.strList("highlights"),
            conclusion = obj.str("conclusion"),
            uncertainties = obj.strList("uncertainties"),
            actions = obj.strList("actions"),
        )
    }

    private fun JsonObject.str(k: String): String? =
        (this[k] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotBlank() }?.take(240)

    private fun JsonObject.strList(k: String): List<String> =
        (this[k] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotBlank)?.take(180) }
            ?.take(6)
            .orEmpty()
}
