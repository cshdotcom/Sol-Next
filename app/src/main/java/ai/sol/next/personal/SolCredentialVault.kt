/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
 */

package ai.sol.next.personal

import android.content.Context
import java.io.File
import java.util.Base64
import java.util.UUID
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Hardware-Backed AndroidKeyStore AES-256-GCM Local Keychain Vault for Sol Next.
 * Zero plaintext on disk, crash-safe atomic writes (`SolLocalCipher.writeBytesAtomically`),
 * thread-safe concurrent access, and instant lookup/save/directory listing for authorized work logins.
 */
class SolCredentialVault internal constructor(
    private val vaultFile: File,
    cipherAlias: String = KEY_ALIAS,
) {
    constructor(context: Context) : this(
        vaultFile = File(context.applicationContext.filesDir, "sol_keychain_vault_v1.enc"),
        cipherAlias = KEY_ALIAS,
    )

    @Serializable
    data class CredentialRecord(
        val id: String,
        val service: String,
        val account: String = "",
        val secret: String = "",
        val note: String = "",
        val updatedAtMs: Long = 0L,
    )

    @Serializable
    private data class VaultPayload(
        val version: Int = 1,
        val items: List<CredentialRecord> = emptyList(),
    )

    private val cipher = SolLocalCipher(cipherAlias)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val lock = Any()

    fun listServiceDirectory(): String = synchronized(lock) {
        val items = readAllUnlocked()
        if (items.isEmpty()) return "本机加密钥匙串暂无保存条目（可用 keychain_vault op=save 存入）"
        buildString {
            appendLine("本机硬件加密钥匙串目录（共 ${items.size} 项）：")
            items.forEachIndexed { idx, r ->
                appendLine("${idx + 1}. ${r.service} | 账号=${r.account.ifBlank { "-" }} | id=${r.id}")
            }
        }.trim()
    }

    fun save(service: String, account: String, secret: String, note: String = ""): CredentialRecord = synchronized(lock) {
        val cleanService = service.trim()
        require(cleanService.isNotEmpty()) { "凭证服务名称不能为空" }
        val items = readAllUnlocked().toMutableList()
        val now = System.currentTimeMillis()
        val existingIdx = items.indexOfFirst {
            it.service.equals(cleanService, ignoreCase = true) &&
                (account.isBlank() || it.account.equals(account.trim(), ignoreCase = true))
        }
        val rec = if (existingIdx >= 0) {
            items[existingIdx].copy(
                service = cleanService,
                account = account.trim().ifBlank { items[existingIdx].account },
                secret = secret,
                note = note.trim().ifBlank { items[existingIdx].note },
                updatedAtMs = now,
            ).also { items[existingIdx] = it }
        } else {
            CredentialRecord(
                id = UUID.randomUUID().toString().take(8),
                service = cleanService,
                account = account.trim(),
                secret = secret,
                note = note.trim(),
                updatedAtMs = now,
            ).also { items.add(0, it) }
        }
        val bounded = items.take(MAX_RECORDS)
        writeAllUnlocked(bounded)
        rec
    }

    fun lookup(query: String): CredentialRecord? = synchronized(lock) {
        val q = query.trim()
        if (q.isEmpty()) return null
        val items = readAllUnlocked()
        items.firstOrNull { it.service.equals(q, ignoreCase = true) || it.id.equals(q, ignoreCase = true) }
            ?: items.firstOrNull {
                it.service.contains(q, ignoreCase = true) ||
                    it.account.contains(q, ignoreCase = true) ||
                    it.note.contains(q, ignoreCase = true)
            }
    }

    fun delete(query: String): Boolean = synchronized(lock) {
        val q = query.trim()
        if (q.isEmpty()) return false
        val items = readAllUnlocked().toMutableList()
        val byId = items.indexOfFirst { it.id.equals(q, ignoreCase = true) }
        val removed = if (byId >= 0) {
            items.removeAt(byId)
            true
        } else {
            items.removeAll { it.service.equals(q, ignoreCase = true) }
        }
        if (removed) writeAllUnlocked(items)
        removed
    }

    private fun readAllUnlocked(): List<CredentialRecord> {
        if (!vaultFile.isFile) return emptyList()
        val rawBytes = runCatching { vaultFile.readBytes() }.getOrNull() ?: return emptyList()
        if (rawBytes.isEmpty()) return emptyList()

        // Primary format: SolLocalCipher binary [1B ivLen][iv][ciphertext+tag]
        val plainPrimary = runCatching { String(cipher.decrypt(rawBytes), Charsets.UTF_8) }.getOrNull()
        if (plainPrimary != null) {
            return runCatching { json.decodeFromString<VaultPayload>(plainPrimary).items }.getOrDefault(emptyList())
        }

        // Seamless backward-compatible fallback: legacy Base64(iv):Base64(ct) text format
        return runCatching {
            val parts = String(rawBytes, Charsets.UTF_8).trim().split(':')
            if (parts.size != 2) return emptyList()
            val iv = Base64.getDecoder().decode(parts[0])
            val ct = Base64.getDecoder().decode(parts[1])
            val combined = ByteArray(1 + iv.size + ct.size)
            combined[0] = iv.size.toByte()
            System.arraycopy(iv, 0, combined, 1, iv.size)
            System.arraycopy(ct, 0, combined, 1 + iv.size, ct.size)
            val plain = String(cipher.decrypt(combined), Charsets.UTF_8)
            json.decodeFromString<VaultPayload>(plain).items
        }.getOrDefault(emptyList())
    }

    private fun writeAllUnlocked(items: List<CredentialRecord>) {
        val plain = json.encodeToString(VaultPayload(items = items)).toByteArray(Charsets.UTF_8)
        val enc = cipher.encrypt(plain)
        SolLocalCipher.writeBytesAtomically(vaultFile, enc)
    }

    companion object {
        private const val KEY_ALIAS = "sol_next_keychain_aes256_v1"
        private const val MAX_RECORDS = 200
    }
}
