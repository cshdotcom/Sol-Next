/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.auth

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.media.MediaDrm
import android.os.Build
import android.provider.Settings
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import android.util.Base64
import java.io.File
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.UUID

/**
 * Hardware-backed Android device proof & per-request ECDSA PoP signer for `sol-trial-gateway`.
 *
 * Implements the 4-Team Council security design:
 *  - Non-exportable ECDSA P-256 key inside Android Keystore (StrongBox / TEE).
 *  - Server-challenge Key Attestation X.509 certificate chain (`setAttestationChallenge(nonce)`)
 *    verifiable server-side via OID `1.3.6.1.4.1.11129.2.1.17` with zero GMS dependency.
 *  - Privacy-preserving SHA-256 Widevine DRM Hardware ID (survives app uninstall/reinstall).
 *  - Per-request ECDSA-SHA256 Proof-of-Possession headers (`X-Sol-Ts`, `X-Sol-Nonce`, `X-Sol-Sig`)
 *    binding `method|path|ts|nonce|sha256(rawBody)` to this physical device.
 */
object SolDeviceAttestation {
    private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
    private const val DEVICE_KEY_ALIAS = "sol_trial_device_ec_v1"
    private const val ATTEST_EPHEMERAL_ALIAS = "sol_trial_attest_tmp_v1"
    private val WIDEVINE_UUID = UUID(-0x121074568629b532L, -0x5c37d8232ae2de13L)
    private val rng = SecureRandom()

    data class DeviceProofSnapshot(
        val widevineHash: String,
        val androidIdHash: String,
        val pubKeyB64: String,
        val attestationLevel: String, // "strongbox" | "tee" | "software" | "unknown"
        val hasHardwareKeystore: Boolean,
        val isEmulator: Boolean,
        val isRooted: Boolean,
        val isDebuggable: Boolean,
        val apkCertSha256: String,
        val deviceModel: String,
        val romFingerprint: String,
        val appVersion: String,
    )

    data class PoPHeaders(
        val ts: String,
        val nonce: String,
        val sig: String,
    )

    private val keyLock = Any()

    fun ensureDeviceKeyPair(): Boolean = synchronized(keyLock) {
        runCatching {
            val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
            if (ks.containsAlias(DEVICE_KEY_ALIAS)) return@runCatching true
            generateEcKey(DEVICE_KEY_ALIAS, challenge = null, tryStrongBox = true)
            true
        }.getOrDefault(false)
    }

    private fun generateEcKey(alias: String, challenge: ByteArray?, tryStrongBox: Boolean) {
        val kpg = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, KEYSTORE_PROVIDER)
        fun buildSpec(useStrongBox: Boolean): KeyGenParameterSpec {
            val b = KeyGenParameterSpec.Builder(
                alias,
                KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY,
            )
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                .setDigests(KeyProperties.DIGEST_SHA256)
            if (challenge != null && challenge.isNotEmpty()) {
                b.setAttestationChallenge(challenge)
            }
            if (useStrongBox && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                b.setIsStrongBoxBacked(true)
            }
            return b.build()
        }
        if (tryStrongBox && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching {
                kpg.initialize(buildSpec(true))
                kpg.generateKeyPair()
                return
            }
        }
        kpg.initialize(buildSpec(false))
        kpg.generateKeyPair()
    }

    /** Generates an attestation certificate chain bound to the server's one-time challenge nonce. */
    fun collectAttestationChainB64(challengeNonce: String): List<String> = synchronized(keyLock) {
        runCatching {
            val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
            if (ks.containsAlias(ATTEST_EPHEMERAL_ALIAS)) {
                runCatching { ks.deleteEntry(ATTEST_EPHEMERAL_ALIAS) }
            }
            generateEcKey(
                alias = ATTEST_EPHEMERAL_ALIAS,
                challenge = challengeNonce.toByteArray(Charsets.UTF_8),
                tryStrongBox = true,
            )
            val chain = ks.getCertificateChain(ATTEST_EPHEMERAL_ALIAS) ?: return@runCatching emptyList()
            chain.map { cert -> Base64.encodeToString(cert.encoded, Base64.NO_WRAP) }
        }.getOrDefault(emptyList())
    }

    /**
     * Ensures a hardware-backed ECDSA device keypair exists and exports its X.509 attestation chain.
     * When [challengeNonce] is non-blank, rotates/regenerates [DEVICE_KEY_ALIAS] bound directly to
     * `setAttestationChallenge(challengeNonce)` so the exported certificate chain's leaf public key
     * ALWAYS matches the [DEVICE_KEY_ALIAS] signing key used by [signMessage] and [devicePublicKeySpkiB64].
     */
    fun ensureKeyAndExportCertChain(challengeNonce: String? = null): List<String> = synchronized(keyLock) {
        runCatching {
            val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
            val cleanNonce = challengeNonce?.trim().orEmpty()
            if (cleanNonce.isNotEmpty()) {
                val nonceBytes = cleanNonce.toByteArray(Charsets.UTF_8)
                // Rotate device key alias bound directly to the fresh server challenge nonce so both
                // the exported attestation chain AND subsequent PoP signatures use the exact same hardware key.
                if (ks.containsAlias(DEVICE_KEY_ALIAS)) {
                    runCatching { ks.deleteEntry(DEVICE_KEY_ALIAS) }
                }
                val rotatedOk = runCatching {
                    generateEcKey(
                        alias = DEVICE_KEY_ALIAS,
                        challenge = nonceBytes,
                        tryStrongBox = true,
                    )
                    true
                }.getOrDefault(false)
                if (!rotatedOk && !ks.containsAlias(DEVICE_KEY_ALIAS)) {
                    // Fallback on devices whose Keystore rejects attestation challenge: generate DEVICE_KEY_ALIAS
                    // without challenge and export its own chain so leaf cert public key ALWAYS matches signing key.
                    generateEcKey(alias = DEVICE_KEY_ALIAS, challenge = null, tryStrongBox = true)
                }
            } else if (!ks.containsAlias(DEVICE_KEY_ALIAS)) {
                generateEcKey(
                    alias = DEVICE_KEY_ALIAS,
                    challenge = null,
                    tryStrongBox = true,
                )
            }
            val chain = ks.getCertificateChain(DEVICE_KEY_ALIAS) ?: return@runCatching emptyList()
            val signingCert = ks.getCertificate(DEVICE_KEY_ALIAS) ?: return@runCatching emptyList()
            val leafCert = chain.firstOrNull() ?: return@runCatching emptyList()
            if (!MessageDigest.isEqual(leafCert.publicKey.encoded, signingCert.publicKey.encoded)) {
                return@runCatching emptyList()
            }
            chain.map { cert -> Base64.encodeToString(cert.encoded, Base64.NO_WRAP) }
        }.getOrDefault(emptyList())
    }

    fun devicePublicKeySpkiB64(): String = synchronized(keyLock) {
        runCatching {
            ensureDeviceKeyPair()
            val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
            val cert = ks.getCertificate(DEVICE_KEY_ALIAS) ?: return@runCatching ""
            Base64.encodeToString(cert.publicKey.encoded, Base64.NO_WRAP)
        }.getOrDefault("")
    }

    fun signMessage(message: String): String = synchronized(keyLock) {
        runCatching {
            ensureDeviceKeyPair()
            val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
            val priv = ks.getKey(DEVICE_KEY_ALIAS, null) as? PrivateKey ?: return@runCatching ""
            val sig = Signature.getInstance("SHA256withECDSA")
            sig.initSign(priv)
            sig.update(message.toByteArray(Charsets.UTF_8))
            Base64.encodeToString(sig.sign(), Base64.NO_WRAP)
        }.getOrDefault("")
    }

    /**
     * Signs per-request Proof-of-Possession headers:
     * `ECDSA-SHA256(method|path|ts|nonce|sha256(rawBody))`
     */
    fun signRequestPoP(method: String, path: String, rawBody: ByteArray): PoPHeaders {
        val ts = (System.currentTimeMillis() / 1000L).toString()
        val nonceBytes = ByteArray(12).also { rng.nextBytes(it) }
        val nonce = nonceBytes.joinToString("") { "%02x".format(it) }
        val bodyHash = sha256Hex(rawBody)
        val payload = "${method.uppercase()}|$path|$ts|$nonce|$bodyHash"
        val sig = signMessage(payload)
        return PoPHeaders(ts = ts, nonce = nonce, sig = sig)
    }

    /** Solves server-issued adaptive Hashcash PoW (`SHA-256(nonce:seed:counter)` leading zero bits). */
    fun solvePoW(nonce: String, seed: String, difficulty: Int): String {
        if (difficulty <= 0 || nonce.isBlank()) return ""
        val md = MessageDigest.getInstance("SHA-256")
        var counter = 0L
        while (counter < 12_000_000L) {
            val cand = counter.toString()
            md.reset()
            val digest = md.digest("$nonce:$seed:$cand".toByteArray(Charsets.UTF_8))
            if (hasLeadingZeroBits(digest, difficulty)) return cand
            counter++
        }
        return ""
    }

    private fun hasLeadingZeroBits(bytes: ByteArray, required: Int): Boolean {
        var zeros = 0
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            if (v == 0) {
                zeros += 8
                if (zeros >= required) return true
                continue
            }
            zeros += Integer.numberOfLeadingZeros(v) - 24
            return zeros >= required
        }
        return zeros >= required
    }

    fun collectDeviceProof(context: Context): DeviceProofSnapshot {
        ensureDeviceKeyPair()
        val widevine = computeWidevineHash()
        val androidId = runCatching {
            val raw = Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID).orEmpty()
            if (raw.isNotBlank()) sha256Hex("aid:$raw".toByteArray(Charsets.UTF_8)) else ""
        }.getOrDefault("")
        val level = detectKeystoreSecurityLevel()
        val isDebug = (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        val appVer = runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()
        }.getOrDefault("0.3.0")

        return DeviceProofSnapshot(
            widevineHash = widevine,
            androidIdHash = androidId,
            pubKeyB64 = devicePublicKeySpkiB64(),
            attestationLevel = level,
            hasHardwareKeystore = level == "strongbox" || level == "tee",
            isEmulator = detectEmulator(),
            isRooted = detectRoot(),
            isDebuggable = isDebug,
            apkCertSha256 = computeApkSignatureSha256(context),
            deviceModel = "${Build.MANUFACTURER} ${Build.MODEL}".trim(),
            romFingerprint = Build.FINGERPRINT.orEmpty().take(120),
            appVersion = appVer,
        )
    }

    private fun computeWidevineHash(): String = runCatching {
        val drm = MediaDrm(WIDEVINE_UUID)
        try {
            val raw = drm.getPropertyByteArray(MediaDrm.PROPERTY_DEVICE_UNIQUE_ID)
            if (raw.isEmpty()) "" else sha256Hex(raw)
        } finally {
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) drm.close() else @Suppress("DEPRECATION") drm.release()
            }
        }
    }.getOrDefault("")

    private fun detectKeystoreSecurityLevel(): String = synchronized(keyLock) {
        runCatching {
            val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
            val priv = ks.getKey(DEVICE_KEY_ALIAS, null) as? PrivateKey ?: return@runCatching "unknown"
            val factory = KeyFactory.getInstance(priv.algorithm, KEYSTORE_PROVIDER)
            val info = factory.getKeySpec(priv, KeyInfo::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                when (info.securityLevel) {
                    KeyProperties.SECURITY_LEVEL_STRONGBOX -> "strongbox"
                    KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT -> "tee"
                    KeyProperties.SECURITY_LEVEL_SOFTWARE -> "software"
                    else -> "unknown"
                }
            } else {
                @Suppress("DEPRECATION")
                if (info.isInsideSecureHardware) "tee" else "software"
            }
        }.getOrDefault("unknown")
    }

    private fun detectEmulator(): Boolean {
        val fp = Build.FINGERPRINT.orEmpty().lowercase()
        val model = Build.MODEL.orEmpty().lowercase()
        val hw = Build.HARDWARE.orEmpty().lowercase()
        val product = Build.PRODUCT.orEmpty().lowercase()
        val brand = Build.BRAND.orEmpty().lowercase()
        return fp.contains("generic") || fp.contains("emulator") || fp.contains("sdk_gphone") ||
            model.contains("emulator") || model.contains("android sdk built for") ||
            hw.contains("goldfish") || hw.contains("ranchu") ||
            product.contains("sdk_gphone") || product.contains("vbox86p") ||
            (brand.startsWith("generic") && Build.DEVICE.orEmpty().lowercase().startsWith("generic"))
    }

    private fun detectRoot(): Boolean {
        val tags = Build.TAGS.orEmpty()
        if (tags.contains("test-keys")) return true
        val paths = arrayOf("/system/bin/su", "/system/xbin/su", "/sbin/su", "/data/local/su", "/data/local/bin/su")
        return paths.any { File(it).exists() }
    }

    @Suppress("DEPRECATION")
    private fun computeApkSignatureSha256(context: Context): String = runCatching {
        val pm = context.packageManager
        val sigBytes = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val info = pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            info.signingInfo?.apkContentsSigners?.firstOrNull()?.toByteArray()
        } else {
            val info = pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES)
            info.signatures?.firstOrNull()?.toByteArray()
        }
        if (sigBytes == null || sigBytes.isEmpty()) "" else sha256Hex(sigBytes)
    }.getOrDefault("")

    fun sha256Hex(bytes: ByteArray): String {
        val d = MessageDigest.getInstance("SHA-256").digest(bytes)
        return d.joinToString("") { "%02x".format(it) }
    }
}
