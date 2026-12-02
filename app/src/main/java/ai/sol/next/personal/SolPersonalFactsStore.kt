/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.personal

import ai.sol.next.core.privacy.SolPrivacyRedactor
import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.File
import java.util.UUID

data class SolPersonalFact(
    val id: String,
    val fact: String,
    val category: String = "偏好",
    val createdAtMs: Long = System.currentTimeMillis(),
)

/**
 * Hardware-backed encrypted local Personal Facts store for the Personal Twin.
 * Stored as AES-256-GCM ciphertext inside `<filesDir>/personal/facts_v1.enc`.
 *
 * Every fact is automatically scrubbed through [SolPrivacyRedactor.redact] before persisting
 * so national IDs, bank cards, API keys, and explicit passwords are never written to disk.
 */
class SolPersonalFactsStore internal constructor(
    private val file: File,
    cipherAlias: String = DEFAULT_CIPHER_ALIAS,
) {
    constructor(context: Context) : this(
        file = File(File(context.applicationContext.filesDir, "personal"), FILE_NAME),
    )

    private val cipher = SolLocalCipher(cipherAlias)
    private val lock = Any()

    @Volatile
    var loadFailed: Boolean = false
        private set

    private val _facts = MutableStateFlow<List<SolPersonalFact>>(loadInternal())
    val facts: StateFlow<List<SolPersonalFact>> = _facts.asStateFlow()

    fun addFact(
        fact: String,
        category: String = "偏好",
        explicitId: String? = null,
    ): SolPersonalFact {
        val clean = SolPrivacyRedactor.redact(fact.trim()).trim().take(240)
        require(clean.isNotEmpty()) { "记忆内容不能为空" }
        val cleanCat = normalizeCategory(category)
        val cleanExplicitId = explicitId?.trim()?.takeIf { it.isNotEmpty() }
        return synchronized(lock) {
            if (loadFailed && !tryRecoverIfLoadFailedLocked()) {
                throw IllegalStateException("个人记忆加密库暂时无法解锁，已阻止覆写以保护原有记忆")
            }
            val current = _facts.value
            val matchById = cleanExplicitId?.let { targetId -> current.firstOrNull { it.id == targetId } }
            val matchByFact = current.firstOrNull { it.fact.equals(clean, ignoreCase = true) }
            val existing = matchById ?: matchByFact
            val resolvedId = cleanExplicitId ?: existing?.id ?: "f_${UUID.randomUUID().toString().take(8)}"
            val entry = SolPersonalFact(
                id = resolvedId,
                fact = clean,
                category = cleanCat,
                createdAtMs = System.currentTimeMillis(),
            )
            // Deduplicate by BOTH resolvedId and matched text/id so LazyColumn never sees duplicate keys.
            val remaining = current.filterNot { item ->
                item.id == resolvedId ||
                    (existing != null && item.id == existing.id) ||
                    item.fact.equals(clean, ignoreCase = true)
            }
            val updated = (listOf(entry) + remaining).take(MAX_FACTS)
            persistInternal(updated)
            _facts.value = updated
            entry
        }
    }

    /** Adds a structured user fact (`category`, optional `key`, `value`) scrubbed via [SolPrivacyRedactor.redact]. */
    fun addUserFact(
        category: String,
        key: String,
        value: String,
        explicitId: String? = null,
    ): SolPersonalFact {
        val formatted = formatAndRedactUserFact(key, value)
        require(formatted.isNotEmpty()) { "记忆内容不能为空" }
        return addFact(fact = formatted, category = normalizeCategory(category), explicitId = explicitId)
    }

    fun deleteFact(id: String): Boolean = synchronized(lock) {
        if (loadFailed && !tryRecoverIfLoadFailedLocked()) return@synchronized false
        val current = _facts.value
        val updated = current.filterNot { it.id == id }
        if (updated.size == current.size) return@synchronized false
        persistInternal(updated)
        _facts.value = updated
        true
    }

    fun deleteByText(factText: String): Boolean = synchronized(lock) {
        if (loadFailed && !tryRecoverIfLoadFailedLocked()) return@synchronized false
        val clean = factText.trim()
        if (clean.isEmpty()) return@synchronized false
        val current = _facts.value
        val updated = current.filterNot { it.fact.equals(clean, ignoreCase = true) }
        if (updated.size == current.size) return@synchronized false
        persistInternal(updated)
        _facts.value = updated
        true
    }

    fun search(query: String, limit: Int = 10): List<SolPersonalFact> {
        val q = query.trim().lowercase()
        val list = _facts.value
        if (q.isEmpty()) return list.take(limit)
        val tokens = q.split(Regex("[\\s,，、；;]+")).filter { it.length >= 2 }
        return list.filter { item ->
            val hay = "${item.category} ${item.fact}".lowercase()
            hay.contains(q) || (tokens.isNotEmpty() && tokens.any { hay.contains(it) })
        }.ifEmpty { list }.take(limit)
    }

    fun clearAll() = synchronized(lock) {
        if (loadFailed && !tryRecoverIfLoadFailedLocked()) {
            throw IllegalStateException("个人记忆加密库暂时无法解锁，已阻止清空覆写")
        }
        persistInternal(emptyList())
        _facts.value = emptyList()
    }

    fun clearAllFacts() = clearAll()

    private fun tryRecoverIfLoadFailedLocked(): Boolean {
        val reloaded = loadInternal()
        if (loadFailed) return false
        _facts.value = reloaded
        return true
    }

    private fun loadInternal(): List<SolPersonalFact> = synchronized(lock) {
        if (!file.isFile) {
            loadFailed = false
            return emptyList()
        }
        val rawBytes = try {
            file.readBytes()
        } catch (_: Throwable) {
            loadFailed = true
            return emptyList()
        }
        if (rawBytes.isEmpty()) {
            loadFailed = false
            return emptyList()
        }
        return runCatching {
            val plain = cipher.decrypt(rawBytes).toString(Charsets.UTF_8)
            val arr = factsJson.parseToJsonElement(plain).jsonArray
            val seenIds = HashSet<String>(arr.size)
            val loaded = buildList(arr.size) {
                for (i in arr.indices) {
                    val obj = runCatching { arr[i].jsonObject }.getOrNull() ?: continue
                    val fact = (obj["fact"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                    if (fact.isNotEmpty()) {
                        var candidateId = (obj["id"] as? JsonPrimitive)?.contentOrNull?.trim()?.ifBlank { null } ?: "f_$i"
                        if (!seenIds.add(candidateId)) {
                            candidateId = "f_${i}_${UUID.randomUUID().toString().take(6)}"
                            seenIds.add(candidateId)
                        }
                        add(
                            SolPersonalFact(
                                id = candidateId,
                                fact = fact,
                                category = normalizeCategory((obj["category"] as? JsonPrimitive)?.contentOrNull.orEmpty()),
                                createdAtMs = (obj["createdAtMs"] as? JsonPrimitive)?.longOrNull ?: 0L,
                            ),
                        )
                    }
                }
            }
            loadFailed = false
            loaded
        }.getOrElse {
            // Existing non-empty vault file failed to decrypt/parse — block destructive overwrites!
            loadFailed = true
            emptyList()
        }
    }

    private fun persistInternal(items: List<SolPersonalFact>) {
        if (loadFailed) return
        runCatching {
            val arr = buildJsonArray {
                for (item in items) {
                    add(
                        buildJsonObject {
                            put("id", item.id)
                            put("fact", item.fact)
                            put("category", item.category)
                            put("createdAtMs", item.createdAtMs)
                        },
                    )
                }
            }
            val enc = cipher.encrypt(arr.toString().toByteArray(Charsets.UTF_8))
            SolLocalCipher.writeBytesAtomically(file, enc)
        }
    }

    companion object {
        private val factsJson = Json { ignoreUnknownKeys = true; isLenient = true }
        private const val FILE_NAME = "facts_v1.enc"
        private const val DEFAULT_CIPHER_ALIAS = "sol-next-personal-facts-aes"
        private const val MAX_FACTS = 120

        val CATEGORIES = listOf("偏好", "习惯", "日程")

        fun normalizeCategory(raw: String): String = when (raw.trim().lowercase()) {
            "habit", "习惯", "作息" -> "习惯"
            "schedule", "日程", "计划", "提醒", "约定" -> "日程"
            "preference", "偏好", "profile", "资料", "note", "备注", "" -> "偏好"
            else -> raw.trim().take(16)
        }

        fun formatAndRedactUserFact(key: String, value: String): String {
            val cleanKey = SolPrivacyRedactor.redact(key.trim()).trim().take(40)
            val cleanVal = SolPrivacyRedactor.redact(value.trim()).trim().take(196)
            return when {
                cleanVal.isEmpty() -> cleanKey
                cleanKey.isEmpty() -> cleanVal
                else -> "$cleanKey：$cleanVal"
            }.take(240)
        }
    }
}
