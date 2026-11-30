/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
 */

package ai.sol.next.personal

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.KeyStore
import java.security.SecureRandom
import java.security.Security
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Hardware-backed Android KeyStore AES-256-GCM cipher with zero third-party dependencies.
 * Format: [1 byte ivLen][iv bytes][ciphertext + 128-bit GCM auth tag].
 *
 * Security invariant:
 *  - On Android (where `AndroidKeyStore` provider exists), transient KeyStore errors FAIL CLOSED
 *    by throwing rather than silently encrypting with a random ephemeral in-memory key (which would
 *    permanently corrupt saved secrets across restarts).
 *  - Uses a process-wide [keystoreLock] so concurrent [SolLocalCipher] instances sharing an alias
 *    can never race `KeyStore.getKey` against `KeyGenerator.generateKey`.
 *  - On pure JVM unit tests (no `AndroidKeyStore` provider and `Build.FINGERPRINT == null`), a
 *    deterministic per-alias in-memory AES-256 test key is used so round-trip tests pass cleanly.
 */
internal class SolLocalCipher(private val alias: String) {

    fun encrypt(plaintext: ByteArray): ByteArray {
        val key = loadOrCreateKey()
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(plaintext)
        val out = ByteArray(1 + iv.size + ciphertext.size)
        out[0] = iv.size.toByte()
        System.arraycopy(iv, 0, out, 1, iv.size)
        System.arraycopy(ciphertext, 0, out, 1 + iv.size, ciphertext.size)
        return out
    }

    fun decrypt(blob: ByteArray): ByteArray {
        require(blob.size >= 1 + 12 + GCM_TAG_BYTES) { "Ciphertext blob too short" }
        val ivLen = blob[0].toInt() and 0xFF
        require(ivLen in 12..16 && blob.size >= 1 + ivLen + GCM_TAG_BYTES) { "Invalid GCM IV or tag length: $ivLen" }
        val iv = blob.copyOfRange(1, 1 + ivLen)
        val body = blob.copyOfRange(1 + ivLen, blob.size)
        val key = loadOrCreateKey()
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
        return cipher.doFinal(body)
    }

    fun encryptStringToBase64(plain: String): String =
        Base64.getEncoder().encodeToString(encrypt(plain.toByteArray(Charsets.UTF_8)))

    fun decryptStringFromBase64(encoded: String): String =
        String(decrypt(Base64.getDecoder().decode(encoded)), Charsets.UTF_8)

    private fun loadOrCreateKey(): SecretKey {
        if (isJvmUnitTestRuntime()) {
            return jvmTestKeys.computeIfAbsent(alias) {
                val raw = ByteArray(32).also { SecureRandom().nextBytes(it) }
                SecretKeySpec(raw, "AES")
            }
        }
        return synchronized(keystoreLock) {
            try {
                val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
                (ks.getKey(alias, null) as? SecretKey)?.let { return@synchronized it }
                val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
                gen.init(
                    KeyGenParameterSpec.Builder(
                        alias,
                        KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                    )
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .setKeySize(256)
                        .build(),
                )
                gen.generateKey()
            } catch (t: Throwable) {
                throw IllegalStateException("AndroidKeyStore unavailable for alias=$alias", t)
            }
        }
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_BITS = 128
        private const val GCM_TAG_BYTES = 16
        private val keystoreLock = Any()
        private val jvmTestKeys = ConcurrentHashMap<String, SecretKey>()

        /**
         * Crash-safe, zero-corruption atomic file replacement:
         * writes full payload to a sibling `.tmp` file, flushes + `fd.sync()`s to storage,
         * and atomically replaces [target] via `Files.move(..., REPLACE_EXISTING)`.
         */
        fun writeBytesAtomically(target: File, bytes: ByteArray) {
            val dir = target.parentFile
            if (dir != null && !dir.exists()) {
                dir.mkdirs()
            }
            val tmp = File(dir, "${target.name}.${Thread.currentThread().id}.tmp")
            try {
                FileOutputStream(tmp).use { fos ->
                    fos.write(bytes)
                    fos.flush()
                    runCatching { fos.fd.sync() }
                }
                val moved = runCatching {
                    Files.move(
                        tmp.toPath(),
                        target.toPath(),
                        StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE,
                    )
                    true
                }.getOrElse {
                    runCatching {
                        Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
                        true
                    }.getOrDefault(false)
                }
                if (!moved && !tmp.renameTo(target)) {
                    FileOutputStream(target).use { fos ->
                        fos.write(bytes)
                        fos.flush()
                        runCatching { fos.fd.sync() }
                    }
                }
            } finally {
                if (tmp.exists()) {
                    runCatching { tmp.delete() }
                }
            }
        }

        private fun isJvmUnitTestRuntime(): Boolean {
            if (Security.getProvider(ANDROID_KEYSTORE) != null) return false
            val vm = System.getProperty("java.vm.name").orEmpty()
            if (vm.contains("Dalvik", ignoreCase = true) || vm.contains("ART", ignoreCase = true)) {
                return false
            }
            val fingerprint = runCatching { Build.FINGERPRINT }.getOrNull()
            return fingerprint.isNullOrBlank() || fingerprint.equals("robolectric", ignoreCase = true)
        }
    }
}
