/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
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

    private sealed class ReadVaultResult {
        data class Loaded(val items: List<CredentialRecord>) : ReadVaultResult()
        data class Failed(val reason: String, val cause: Throwable? = null) : ReadVaultResult()
    }

    private val cipher = SolLocalCipher(cipherAlias)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val lock = Any()

    @Volatile
    var loadFailed: Boolean = false
        private set

    fun listServiceDirectory(): String = synchronized(lock) {
        val items = when (val res = readAllResultUnlocked()) {
            is ReadVaultResult.Failed ->
                return "⚠️ 本机加密钥匙串暂时无法解锁（${res.reason}），已阻止覆写以保护原有凭证，请稍后重试。"
            is ReadVaultResult.Loaded -> res.items
        }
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
        val loaded = when (val res = readAllResultUnlocked()) {
            is ReadVaultResult.Failed -> throw IllegalStateException(res.reason, res.cause)
            is ReadVaultResult.Loaded -> res.items
        }
        val items = loaded.toMutableList()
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
        val items = when (val res = readAllResultUnlocked()) {
            is ReadVaultResult.Failed -> return null
            is ReadVaultResult.Loaded -> res.items
        }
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
        val items = when (val res = readAllResultUnlocked()) {
            is ReadVaultResult.Failed -> return false
            is ReadVaultResult.Loaded -> res.items.toMutableList()
        }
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

    private fun readAllResultUnlocked(): ReadVaultResult {
        if (!vaultFile.isFile) {
            loadFailed = false
            return ReadVaultResult.Loaded(emptyList())
        }
        val rawBytes = try {
            vaultFile.readBytes()
        } catch (t: Throwable) {
            loadFailed = true
            return ReadVaultResult.Failed("无法读取本地加密钥匙串文件", t)
        }
        if (rawBytes.isEmpty()) {
            loadFailed = false
            return ReadVaultResult.Loaded(emptyList())
        }

        // Primary format: SolLocalCipher binary [1B ivLen][iv][ciphertext+tag]
        var primaryErr: Throwable? = null
        val primaryParsed = runCatching {
            val plainPrimary = String(cipher.decrypt(rawBytes), Charsets.UTF_8)
            json.decodeFromString<VaultPayload>(plainPrimary).items
        }.onFailure { primaryErr = it }.getOrNull()
        if (primaryParsed != null) {
            loadFailed = false
            return ReadVaultResult.Loaded(primaryParsed)
        }

        // Seamless backward-compatible fallback: legacy Base64(iv):Base64(ct) text format
        var legacyErr: Throwable? = null
        val legacyParsed = runCatching {
            val parts = String(rawBytes, Charsets.UTF_8).trim().split(':')
            require(parts.size == 2) { "非兼容格式" }
            val iv = Base64.getDecoder().decode(parts[0])
            val ct = Base64.getDecoder().decode(parts[1])
            val combined = ByteArray(1 + iv.size + ct.size)
            combined[0] = iv.size.toByte()
            System.arraycopy(iv, 0, combined, 1, iv.size)
            System.arraycopy(ct, 0, combined, 1 + iv.size, ct.size)
            val plain = String(cipher.decrypt(combined), Charsets.UTF_8)
            json.decodeFromString<VaultPayload>(plain).items
        }.onFailure { legacyErr = it }.getOrNull()
        if (legacyParsed != null) {
            loadFailed = false
            return ReadVaultResult.Loaded(legacyParsed)
        }

        // Non-empty vault file exists on disk, but KeyStore decrypt / JSON parse failed:
        // mark loadFailed so destructive save()/delete() overwrites are strictly blocked!
        loadFailed = true
        return ReadVaultResult.Failed(
            reason = "硬件密钥库解密或解析失败，已阻止覆写以保护原有凭证",
            cause = primaryErr ?: legacyErr,
        )
    }

    private fun writeAllUnlocked(items: List<CredentialRecord>) {
        check(!loadFailed) { "加密钥匙串尚未成功解锁，拒绝覆盖原有数据" }
        val plain = json.encodeToString(VaultPayload(items = items)).toByteArray(Charsets.UTF_8)
        val enc = cipher.encrypt(plain)
        SolLocalCipher.writeBytesAtomically(vaultFile, enc)
    }

    companion object {
        private const val KEY_ALIAS = "sol_next_keychain_aes256_v1"
        private const val MAX_RECORDS = 200
    }
}
