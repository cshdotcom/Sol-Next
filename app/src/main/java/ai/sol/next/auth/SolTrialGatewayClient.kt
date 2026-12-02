/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.auth

import ai.sol.next.core.net.SolSharedHttp
import ai.sol.next.personal.SolLocalCipher
import ai.sol.next.superapp.SolCcSwitchStore
import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Android client for `sol-trial-gateway` (Official DeepSeek ¥5.00 Anti-Abuse Trial Service).
 *
 * Security invariants:
 *  - ZERO raw DeepSeek API key anywhere in the APK or client storage.
 *  - Registers/authenticates with Android Keystore hardware attestation chain + Widevine hash +
 *    adaptive Hashcash PoW + ECDSA challenge signature.
 *  - Activates a managed CC-Switch profile (`relay_sol_deepseek_trial`) backed by the device-bound
 *    bearer token + per-request ECDSA PoP signing (`X-Sol-Ts`, `X-Sol-Nonce`, `X-Sol-Sig`).
 */
class SolTrialGatewayClient(
    context: Context,
    private val ccSwitch: SolCcSwitchStore,
) {
    @Serializable
    data class TrialState(
        val gatewayUrl: String = DEFAULT_TRIAL_GATEWAY_URL,
        val signedIn: Boolean = false,
        val uid: String = "",
        val displayName: String = "",
        val sessionToken: String = "",
        val tier: String = "unclaimed",
        val grantYuan: String = "5.00",
        val unlockedYuan: String = "1.50",
        val spentYuan: String = "0.00",
        val remainingYuan: String = "0.00",
        val totalRemainingYuan: String = "0.00",
        val dripStageLabel: String = "可一键启用 ¥5.00 公益体验额度（官方 DeepSeek 试用），或登录体验网关",
        val shadowReviewPending: Boolean = false,
        val attestationLevel: String = "unknown",
        val completedTaskDays: Int = 0,
        val channelMode: String = "gateway", // "gateway" | "account_charity"
        val explicitlySignedOut: Boolean = false,
    )

    @Serializable
    data class PublicTrialSnapshot(
        val gatewayUrl: String,
        val configured: Boolean,
        val signedIn: Boolean,
        val displayName: String,
        val tier: String,
        val grantYuan: String,
        val unlockedYuan: String,
        val spentYuan: String,
        val remainingYuan: String,
        val totalRemainingYuan: String,
        val dripStageLabel: String,
        val shadowReviewPending: Boolean,
        val attestationLevel: String,
        val completedTaskDays: Int,
        val deviceHasHardwareKeystore: Boolean,
    )

    private val appContext = context.applicationContext
    private val cipher = SolLocalCipher("sol-next-trial-gw-v1-aes")
    private val storeFile = File(File(appContext.filesDir, "config"), "trial_gateway_v1.enc")
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; isLenient = true }
    private val http by lazy {
        SolSharedHttp.baseClient.newBuilder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .callTimeout(25, TimeUnit.SECONDS)
            .build()
    }

    private val stateLock = Any()
    private val sessionGeneration = AtomicLong(0L)
    private val _state = MutableStateFlow(loadPersisted())
    val state: StateFlow<TrialState> = _state.asStateFlow()

    fun setGatewayUrl(rawUrl: String): String {
        val norm = normalizeGatewayBase(rawUrl)
        synchronized(stateLock) {
            val cur = _state.value
            if (!cur.gatewayUrl.equals(norm, ignoreCase = true)) {
                // Changing gateway origin MUST invalidate any existing gateway token so old credentials
                // can never be sent to a different server!
                if (cur.channelMode == "gateway" && cur.sessionToken.isNotBlank()) {
                    val prevToken = cur.sessionToken
                    val prevUrl = cur.gatewayUrl
                    sessionGeneration.incrementAndGet()
                    updateStateLocked {
                        TrialState(gatewayUrl = norm.ifBlank { DEFAULT_TRIAL_GATEWAY_URL })
                    }
                    runCatching { ccSwitch.deleteProfile(TRIAL_PROFILE_ID) }
                    if (prevUrl.isNotBlank() || prevToken.isNotBlank()) {
                        runCatching {
                            ccSwitch.clearSettingsIfMatchesRoute("${prevUrl.trimEnd('/')}/v2/trial/v1", prevToken)
                        }
                    }
                } else {
                    updateStateLocked { it.copy(gatewayUrl = norm) }
                }
            }
        }
        return norm
    }

    fun snapshotJson(): String {
        val s = _state.value
        val hw = runCatching { SolDeviceAttestation.collectDeviceProof(appContext).hasHardwareKeystore }.getOrDefault(false)
        val view = PublicTrialSnapshot(
            gatewayUrl = s.gatewayUrl,
            configured = s.gatewayUrl.isNotBlank(),
            signedIn = s.signedIn,
            displayName = s.displayName,
            tier = s.tier,
            grantYuan = s.grantYuan,
            unlockedYuan = s.unlockedYuan,
            spentYuan = s.spentYuan,
            remainingYuan = s.remainingYuan,
            totalRemainingYuan = s.totalRemainingYuan,
            dripStageLabel = s.dripStageLabel,
            shadowReviewPending = s.shadowReviewPending,
            attestationLevel = s.attestationLevel,
            completedTaskDays = s.completedTaskDays,
            deviceHasHardwareKeystore = hw,
        )
        return json.encodeToString(view)
    }

    /**
     * Full anti-abuse registration flow:
     *   1. POST /v2/trial/challenge
     *   2. Solve adaptive PoW + collect Android Keystore Hardware Attestation cert chain + Widevine hash
     *   3. Sign challenge binding with hardware ECDSA P-256 private key
     *   4. POST /v2/trial/register -> bind managed DeepSeek Trial channel in CC-Switch (zero raw key!)
     */
    suspend fun registerForTrial(
        identifier: String,
        password: String,
        inviteCode: String = "",
        gatewayUrlOverride: String = "",
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val (attemptGen, savedGatewayUrl) = synchronized(stateLock) {
            sessionGeneration.get() to _state.value.gatewayUrl
        }
        val base = normalizeGatewayBase(gatewayUrlOverride.ifBlank { savedGatewayUrl }.ifBlank { DEFAULT_TRIAL_GATEWAY_URL })
        if (base.isBlank()) {
            return@withContext false to "请先填写已部署的 Sol 体验网关地址（例如 https://trial.your-domain.com）"
        }
        // Keep candidate `base` strictly local until authentication returns a valid session token!

        // 1) Request single-use challenge
        val chObj = runCatching {
            val req = Request.Builder()
                .url("$base/v2/trial/challenge")
                .post("{}".toRequestBody(JSON_MEDIA))
                .build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                json.parseToJsonElement(resp.body?.string().orEmpty()) as? JsonObject
            }
        }.getOrNull() ?: return@withContext false to "无法连接体验网关 ($base)，请检查地址或网络"

        val challengeId = chObj.str("challenge_id").orEmpty()
        val nonce = chObj.str("nonce").orEmpty()
        val difficulty = chObj.int("difficulty") ?: 0
        if (challengeId.isBlank() || nonce.isBlank()) {
            return@withContext false to "体验网关挑战响应异常"
        }

        // 2) Hardware proof + Attestation chain + PoW
        val certChain = SolDeviceAttestation.ensureKeyAndExportCertChain(nonce)
        val proof = SolDeviceAttestation.collectDeviceProof(appContext)
        val canonical = canonicalizeClientIdentifier(identifier)
        val bindMsg = "$nonce|${proof.widevineHash}|$canonical"
        val deviceSig = SolDeviceAttestation.signMessage(bindMsg)
        val powSeed = proof.widevineHash.ifBlank { SolDeviceAttestation.sha256Hex(proof.pubKeyB64.toByteArray()) }
        val powSol = if (difficulty > 0) SolDeviceAttestation.solvePoW(nonce, powSeed, difficulty) else ""

        // 3) POST /v2/trial/register
        val bodyJson = buildJsonObject {
            put("identifier", identifier.trim())
            put("password", password)
            put("challenge_id", challengeId)
            put("pow_solution", powSol)
            put("invite_code", inviteCode.trim())
            put("device_model", proof.deviceModel)
            put("rom_fingerprint", proof.romFingerprint)
            put("attestation_chain_b64", buildJsonArray { certChain.forEach { add(JsonPrimitive(it)) } })
            put("device", buildJsonObject {
                put("widevine_hash", proof.widevineHash)
                put("android_id_hash", proof.androidIdHash)
                put("pubkey_b64", proof.pubKeyB64)
                put("signature_b64", deviceSig)
                put("attestation_level", proof.attestationLevel)
                put("has_hardware_keystore", proof.hasHardwareKeystore)
                put("is_emulator", proof.isEmulator)
                put("is_rooted", proof.isRooted)
                put("is_debuggable", proof.isDebuggable)
                put("apk_cert_sha256", proof.apkCertSha256)
                put("app_version", proof.appVersion)
            })
        }

        val (httpCode, respObj) = runCatching {
            val req = Request.Builder()
                .url("$base/v2/trial/register")
                .post(bodyJson.toString().toRequestBody(JSON_MEDIA))
                .build()
            http.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                resp.code to runCatching { json.parseToJsonElement(raw) as? JsonObject }.getOrNull()
            }
        }.getOrElse { return@withContext false to "注册请求超时：${it.message.orEmpty()}" }

        if (httpCode !in 200..299 || respObj == null || respObj.bool("ok") != true) {
            val detail = respObj?.extractDetail("注册未通过（HTTP $httpCode）")
                ?: "注册未通过（HTTP $httpCode）"
            return@withContext false to detail
        }

        when (applyAuthSuccess(base, respObj, expectedGeneration = attemptGen)) {
            AuthCommitResult.INVALID_TOKEN ->
                return@withContext false to "体验网关未返回有效会话令牌，请稍后重试"
            AuthCommitResult.STALE_SESSION ->
                return@withContext false to "登录状态已变更，已忽略过期注册响应，请重试"
            AuthCommitResult.APPLIED -> Unit
        }
        val msg = respObj.str("message") ?: "✓ 已激活 ¥5.00 官方 DeepSeek 体验通道"
        true to msg
    }

    suspend fun loginTrial(
        identifier: String,
        password: String,
        gatewayUrlOverride: String = "",
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val (attemptGen, savedGatewayUrl) = synchronized(stateLock) {
            sessionGeneration.get() to _state.value.gatewayUrl
        }
        val base = normalizeGatewayBase(gatewayUrlOverride.ifBlank { savedGatewayUrl }.ifBlank { DEFAULT_TRIAL_GATEWAY_URL })
        if (base.isBlank()) return@withContext false to "请先填写体验网关地址"
        // Keep candidate `base` strictly local until authentication returns a valid session token!

        val bodyJson = buildJsonObject {
            put("identifier", identifier.trim())
            put("password", password)
        }
        val (httpCode, respObj) = runCatching {
            val req = Request.Builder()
                .url("$base/v2/trial/login")
                .post(bodyJson.toString().toRequestBody(JSON_MEDIA))
                .build()
            http.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                resp.code to runCatching { json.parseToJsonElement(raw) as? JsonObject }.getOrNull()
            }
        }.getOrElse { return@withContext false to "登录请求超时：${it.message.orEmpty()}" }

        if (httpCode !in 200..299 || respObj == null || respObj.bool("ok") != true) {
            val detail = respObj?.extractDetail("登录失败（HTTP $httpCode）") ?: "登录失败（HTTP $httpCode）"
            return@withContext false to detail
        }
        when (applyAuthSuccess(base, respObj, expectedGeneration = attemptGen)) {
            AuthCommitResult.INVALID_TOKEN ->
                return@withContext false to "体验网关未返回有效会话令牌，请稍后重试"
            AuthCommitResult.STALE_SESSION ->
                return@withContext false to "登录状态已变更，已忽略过期登录响应，请重试"
            AuthCommitResult.APPLIED -> Unit
        }
        val msg = respObj.str("message") ?: "✓ 已同步 DeepSeek 官方体验额度"
        true to msg
    }

    suspend fun refreshQuota(): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val (gen, reqUrl, reqToken) = synchronized(stateLock) {
            val cur = _state.value
            Triple(sessionGeneration.get(), cur.gatewayUrl, cur.sessionToken)
        }
        if (reqUrl.isBlank() || reqToken.isBlank()) {
            return@withContext false to "尚未登录体验网关"
        }
        val qObj = runCatching {
            val req = Request.Builder()
                .url("$reqUrl/v2/trial/quota")
                .header("Authorization", "Bearer $reqToken")
                .get()
                .build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                json.parseToJsonElement(resp.body?.string().orEmpty()) as? JsonObject
            }
        }.getOrNull() ?: return@withContext false to "暂未能拉取最新额度"

        val remAfter = synchronized(stateLock) {
            val cur = _state.value
            if (sessionGeneration.get() != gen ||
                !cur.signedIn ||
                cur.channelMode != "gateway" ||
                cur.sessionToken != reqToken ||
                cur.gatewayUrl != reqUrl
            ) {
                return@withContext false to "登录状态已变更，已忽略过期额度响应"
            }
            applyQuotaObjectLocked(reqUrl, reqToken, qObj, activateRoute = false)
            _state.value.remainingYuan
        }
        true to "✓ 剩余体验金 ¥$remAfter"
    }

    /**
     * Syncs the displayed ¥5.00 public-welfare starter quota strictly from the dedicated charity counter
     * (`spentYuan`, NEVER global BYOK/local ledger), preserving server-authoritative gateway sessions.
     */
    fun syncBuiltInCharityQuota(
        spentYuan: Double,
        grantYuan: Double = ai.sol.next.SolNextApp.BUILTIN_CHARITY_GRANT_YUAN,
        accountUid: String? = null,
        accountDisplayName: String? = null,
    ) {
        if (!ai.sol.next.settings.SolModelCredentials.hasDeepseekKey()) return
        synchronized(stateLock) {
            val cur = _state.value
            if (cur.channelMode == "gateway" && cur.sessionToken.isNotBlank()) return
            if (cur.explicitlySignedOut && !cur.signedIn) return
            val safeGrant = grantYuan.coerceAtLeast(0.01)
            val safeSpent = spentYuan.coerceIn(0.0, safeGrant)
            val rem = (safeGrant - safeSpent).coerceIn(0.0, safeGrant)
            val uid = accountUid?.ifBlank { null } ?: cur.uid.ifBlank { "builtin_charity" }
            val display = accountDisplayName?.ifBlank { null } ?: cur.displayName.ifBlank { "Sol 公益体验用户" }
            updateStateLocked { prev ->
                prev.copy(
                    signedIn = true,
                    uid = uid,
                    displayName = display,
                    tier = "charity_5rmb",
                    grantYuan = formatYuan(safeGrant),
                    unlockedYuan = formatYuan(safeGrant),
                    spentYuan = formatYuan(safeSpent),
                    remainingYuan = formatYuan(rem),
                    totalRemainingYuan = formatYuan(rem),
                    dripStageLabel = if (rem > 0.005) {
                        "¥5.00 公益体验额度已就绪（剩余 ¥${formatYuan(rem)}）· 可在模型菜单随时选用"
                    } else {
                        "¥5.00 公益体验额度已用完，可邮件申请公益助学额度或配置自有 API Key"
                    },
                    shadowReviewPending = false,
                    attestationLevel = prev.attestationLevel.takeUnless { it.isBlank() || it == "unknown" } ?: "vault",
                    completedTaskDays = maxOf(prev.completedTaskDays, 1),
                    channelMode = "account_charity",
                    explicitlySignedOut = false,
                )
            }
        }
    }

    /** Convenience overload that reads dedicated charity spend directly from `solApp.settings`. */
    fun syncBuiltInCharityQuota(solApp: ai.sol.next.SolNextApp) {
        val account = runCatching { solApp.accountAuth.account.value }.getOrNull()
        syncBuiltInCharityQuota(
            spentYuan = solApp.settings.computeCharitySpentYuan(),
            grantYuan = ai.sol.next.SolNextApp.BUILTIN_CHARITY_GRANT_YUAN,
            accountUid = account?.uid,
            accountDisplayName = account?.displayName,
        )
    }

    /**
     * Explicitly activates and selects the ¥5.00 Public-Welfare Starter Quota (`SolSettingsStore.BUILTIN_CHARITY_QUOTA`),
     * supporting BOTH an active trial gateway session AND the built-in sealed key.
     * NEVER clears a working gateway session or switches active route unless remaining balance > 0.005!
     */
    fun activateBuiltInCharityQuota(
        solApp: ai.sol.next.SolNextApp,
        identifierHint: String = "",
    ): Pair<Boolean, String> {
        val curSnapshot = synchronized(stateLock) { _state.value }
        val hasGatewaySession = curSnapshot.signedIn &&
            curSnapshot.channelMode == "gateway" &&
            curSnapshot.sessionToken.isNotBlank() &&
            curSnapshot.gatewayUrl.isNotBlank()
        if (hasGatewaySession) {
            if (curSnapshot.shadowReviewPending) {
                return false to "体验额度正在风控复核中，请稍后刷新余额或配置自有 API Key。"
            }
            val gatewayRem = curSnapshot.remainingYuan.toDoubleOrNull()
                ?: curSnapshot.totalRemainingYuan.toDoubleOrNull()
                ?: 0.0
            if (gatewayRem > 0.005) {
                // Keep the working gateway session intact (never wipe token/profile!) and select BUILTIN_CHARITY_QUOTA.
                runCatching { solApp.settings.selectBuiltInCharityQuota() }
                return true to "✓ 已启用并切换到 ¥5.00 公益体验额度（当前剩余 ¥${formatYuan(gatewayRem)}），可直接对话与执行任务！"
            }
            if (!ai.sol.next.settings.SolModelCredentials.hasDeepseekKey()) {
                return false to "¥5.00 公益体验额度已用完，可邮件申请公益助学额度或配置自有 API Key。"
            }
        }

        if (!ai.sol.next.settings.SolModelCredentials.hasDeepseekKey()) {
            return false to "当前版本未预置公益密钥，请在下方登录公益体验网关领取，或配置自有 API Key / 本地模型。"
        }
        val account = runCatching { solApp.accountAuth.account.value }.getOrNull()
        val grant = ai.sol.next.SolNextApp.BUILTIN_CHARITY_GRANT_YUAN
        val spentRmb = solApp.settings.computeCharitySpentYuan().coerceIn(0.0, grant)
        val remaining = (grant - spentRmb).coerceIn(0.0, grant)
        if (remaining <= 0.005) {
            // Confirm remaining > 0.005 BEFORE clearing any session or calling selectBuiltInCharityQuota()!
            synchronized(stateLock) {
                val prev = _state.value
                if (prev.channelMode != "gateway" || prev.sessionToken.isBlank()) {
                    updateStateLocked { cur ->
                        cur.copy(
                            grantYuan = formatYuan(grant),
                            unlockedYuan = formatYuan(grant),
                            spentYuan = formatYuan(spentRmb),
                            remainingYuan = formatYuan(remaining),
                            totalRemainingYuan = formatYuan(remaining),
                            dripStageLabel = "¥5.00 公益体验额度已用完，可邮件申请公益助学额度或配置自有 API Key",
                        )
                    }
                }
            }
            return false to "¥5.00 公益体验额度已用完，可邮件申请公益助学额度或配置自有 API Key。"
        }

        synchronized(stateLock) {
            val prev = _state.value
            val prevGatewayRem = prev.remainingYuan.toDoubleOrNull()
                ?: prev.totalRemainingYuan.toDoubleOrNull()
                ?: 0.0
            if (prev.signedIn &&
                prev.channelMode == "gateway" &&
                prev.sessionToken.isNotBlank() &&
                !prev.shadowReviewPending &&
                prevGatewayRem > 0.005
            ) {
                // Another thread established a working gateway session: preserve it!
                runCatching { solApp.settings.selectBuiltInCharityQuota() }
                return true to "✓ 已启用并切换到 ¥5.00 公益体验额度（当前剩余 ¥${formatYuan(prevGatewayRem)}），可直接对话与执行任务！"
            }
            val prevGatewayToken = prev.sessionToken
            val prevGatewayUrl = prev.gatewayUrl
            sessionGeneration.incrementAndGet()
            val attLabel = prev.attestationLevel.takeUnless { it.isBlank() || it == "unknown" } ?: "vault"
            val uid = account?.uid?.ifBlank { null }
                ?: prev.uid.ifBlank { null }
                ?: "builtin_charity"
            val display = account?.displayName?.ifBlank { null }
                ?: prev.displayName.ifBlank { null }
                ?: identifierHint.trim().ifBlank { "Sol 公益体验用户" }
            updateStateLocked { cur ->
                cur.copy(
                    gatewayUrl = cur.gatewayUrl.ifBlank { DEFAULT_TRIAL_GATEWAY_URL },
                    signedIn = true,
                    uid = uid,
                    displayName = display,
                    sessionToken = "",
                    tier = "charity_5rmb",
                    grantYuan = formatYuan(grant),
                    unlockedYuan = formatYuan(grant),
                    spentYuan = formatYuan(spentRmb),
                    remainingYuan = formatYuan(remaining),
                    totalRemainingYuan = formatYuan(remaining),
                    dripStageLabel = "¥5.00 公益体验额度已启用（剩余 ¥${formatYuan(remaining)}）",
                    shadowReviewPending = false,
                    attestationLevel = attLabel,
                    completedTaskDays = maxOf(cur.completedTaskDays, 1),
                    channelMode = "account_charity",
                    explicitlySignedOut = false,
                )
            }
            if (prevGatewayToken.isNotBlank()) {
                runCatching { ccSwitch.deleteProfile(TRIAL_PROFILE_ID) }
                runCatching {
                    ccSwitch.clearSettingsIfMatchesRoute("${prevGatewayUrl.trimEnd('/')}/v2/trial/v1", prevGatewayToken)
                }
            }
        }
        // Balance > 0.005 confirmed: select the ¥5.00 Public-Welfare Quota profile in Settings!
        runCatching { solApp.settings.selectBuiltInCharityQuota() }
        return true to "✓ 已启用并切换到 ¥5.00 公益体验额度（当前剩余 ¥${formatYuan(remaining)}），可直接对话与执行任务！"
    }

    /**
     * One-tap activation of the ¥5.00 Public-Welfare Starter Quota bound to hardware attestation.
     * Uses dedicated charity metering (`solApp.settings.computeCharitySpentYuan()`), NEVER global BYOK ledger!
     */
    suspend fun claimCharityTrialQuota(
        solApp: ai.sol.next.SolNextApp,
        identifierHint: String = "",
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val curState = synchronized(stateLock) { _state.value }
        if (curState.channelMode == "gateway" && curState.sessionToken.isNotBlank()) {
            return@withContext refreshQuotaSmart(solApp)
        }
        if (ai.sol.next.settings.SolModelCredentials.hasDeepseekKey()) {
            return@withContext activateBuiltInCharityQuota(solApp, identifierHint)
        }
        false to "当前未连接官方公益体验网关，请点击「账号密码登录/注册」通过真机证明向体验网关领取，或邮件联系作者申请公益额度，亦可在模型设置中配置自定义 API Key / 本地模型。"
    }

    /** Refreshes live remaining ¥5.00 balance from server gateway OR dedicated charity counter (never overwrites gateway balances on error!). */
    suspend fun refreshQuotaSmart(solApp: ai.sol.next.SolNextApp): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val cur = synchronized(stateLock) { _state.value }
        if (cur.channelMode == "gateway" && cur.sessionToken.isNotBlank()) {
            val remote = refreshQuota()
            if (remote.first) return@withContext remote
            // Strictly preserve server-authoritative gateway balances on network/server failure!
            return@withContext false to "${remote.second}（已保留上次同步余额 ¥${cur.remainingYuan}）"
        }
        if (cur.signedIn && cur.channelMode == "account_charity") {
            val grant = ai.sol.next.SolNextApp.BUILTIN_CHARITY_GRANT_YUAN
            val spentRmb = solApp.settings.computeCharitySpentYuan().coerceIn(0.0, grant)
            val rem = (grant - spentRmb).coerceIn(0.0, grant)
            syncBuiltInCharityQuota(spentRmb, grant)
            return@withContext true to "✓ 当前公益体验余额 ¥${formatYuan(rem)} / ¥${formatYuan(grant)}"
        }
        false to "尚未启用 ¥5.00 公益体验额度"
    }

    private fun formatYuan(v: Double): String =
        String.format(java.util.Locale.US, "%.2f", v.coerceAtLeast(0.0))

    fun signOutTrial() {
        synchronized(stateLock) {
            val prev = _state.value
            val prevToken = prev.sessionToken
            val prevUrl = prev.gatewayUrl
            sessionGeneration.incrementAndGet()
            updateStateLocked {
                TrialState(
                    gatewayUrl = it.gatewayUrl.ifBlank { DEFAULT_TRIAL_GATEWAY_URL },
                    explicitlySignedOut = true,
                )
            }
            runCatching { ccSwitch.deleteProfile(TRIAL_PROFILE_ID) }
            if (prevToken.isNotBlank() || prevUrl.isNotBlank()) {
                runCatching {
                    ccSwitch.clearSettingsIfMatchesRoute("${prevUrl.trimEnd('/')}/v2/trial/v1", prevToken)
                }
            }
        }
    }

    private enum class AuthCommitResult {
        APPLIED,
        STALE_SESSION,
        INVALID_TOKEN,
    }

    private fun applyAuthSuccess(
        base: String,
        respObj: JsonObject,
        expectedGeneration: Long? = null,
    ): AuthCommitResult {
        val token = respObj.str("session_token").orEmpty().trim()
        if (token.isBlank()) return AuthCommitResult.INVALID_TOKEN
        val uid = respObj.str("uid").orEmpty()
        val display = respObj.str("display_name").orEmpty()
        val qObj = respObj["quota"] as? JsonObject
        synchronized(stateLock) {
            if (expectedGeneration != null && sessionGeneration.get() != expectedGeneration) {
                return AuthCommitResult.STALE_SESSION
            }
            sessionGeneration.incrementAndGet()
            updateStateLocked {
                it.copy(
                    gatewayUrl = base,
                    signedIn = true,
                    uid = uid,
                    displayName = display,
                    sessionToken = token,
                    channelMode = "gateway",
                    explicitlySignedOut = false,
                )
            }
            if (qObj != null) {
                applyQuotaObjectLocked(base, token, qObj, activateRoute = true)
            }
        }
        return AuthCommitResult.APPLIED
    }

    private fun applyQuotaObjectLocked(
        base: String,
        token: String,
        q: JsonObject,
        activateRoute: Boolean = false,
    ) {
        val grant = q.str("grant_yuan") ?: "0.00"
        val unlocked = q.str("unlocked_yuan") ?: "0.00"
        val spent = q.str("spent_yuan") ?: "0.00"
        val rem = q.str("remaining_yuan") ?: "0.00"
        val totalRem = q.str("total_remaining_yuan") ?: rem
        val stage = q.str("drip_stage_label").orEmpty()
        val tier = q.str("tier") ?: "full_5rmb"
        val shadow = q.bool("shadow_review_pending") ?: false
        val att = q.str("attestation_level") ?: "unknown"
        val days = q.int("completed_task_days") ?: 0

        updateStateLocked {
            it.copy(
                gatewayUrl = base,
                sessionToken = token,
                signedIn = token.isNotBlank(),
                channelMode = "gateway",
                explicitlySignedOut = false,
                tier = tier,
                grantYuan = grant,
                unlockedYuan = unlocked,
                spentYuan = spent,
                remainingYuan = rem,
                totalRemainingYuan = totalRem,
                dripStageLabel = stage.ifBlank { it.dripStageLabel },
                shadowReviewPending = shadow,
                attestationLevel = att,
                completedTaskDays = days,
            )
        }

        // Update the managed DeepSeek Trial credential in CC-Switch without hijacking the user's active BYOK/local model.
        // Only activate BUILTIN_CHARITY_QUOTA on explicit login/registration (`activateRoute = true`) with balance > 0.005!
        val remVal = rem.toDoubleOrNull() ?: totalRem.toDoubleOrNull() ?: 0.0
        if (token.isNotBlank() && !shadow && remVal > 0.005) {
            ccSwitch.upsertProfile(
                id = TRIAL_PROFILE_ID,
                name = "Sol 官方 DeepSeek 体验（剩 ¥$rem）",
                kind = "deepseek",
                category = "chat",
                baseUrl = "$base/v2/trial/v1",
                protocol = "openai",
                apiKey = token,
                chatModel = "deepseek-chat",
                imageModel = "",
                videoModel = "",
                portalUrl = "",
                activateFor = "",
            )
            if (activateRoute) {
                runCatching { ccSwitch.selectBuiltInCharityQuotaInSettings() }
            }
        } else {
            runCatching { ccSwitch.deleteProfile(TRIAL_PROFILE_ID) }
        }
    }

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.bool(key: String): Boolean? =
        (this[key] as? JsonPrimitive)?.booleanOrNull

    private fun JsonObject.int(key: String): Int? =
        (this[key] as? JsonPrimitive)?.intOrNull

    private fun JsonObject.extractDetail(fallback: String): String {
        val el = this["detail"] ?: this["message"] ?: this["error"]
        val direct = (el as? JsonPrimitive)?.contentOrNull?.trim()
        if (!direct.isNullOrBlank()) return direct
        val fromObj = (el as? JsonObject)?.let { o ->
            (o["message"] as? JsonPrimitive)?.contentOrNull
                ?: (o["msg"] as? JsonPrimitive)?.contentOrNull
                ?: (o["detail"] as? JsonPrimitive)?.contentOrNull
        }?.trim()
        if (!fromObj.isNullOrBlank()) return fromObj
        val fromArr = (el as? JsonArray)?.firstOrNull()?.let { first ->
            (first as? JsonPrimitive)?.contentOrNull
                ?: (first as? JsonObject)?.let { o ->
                    (o["msg"] as? JsonPrimitive)?.contentOrNull
                        ?: (o["message"] as? JsonPrimitive)?.contentOrNull
                }
        }?.trim()
        return fromArr?.takeIf { it.isNotBlank() } ?: fallback
    }

    private fun canonicalizeClientIdentifier(raw: String): String {
        val s = raw.trim()
        if (s.contains('@')) {
            val low = s.lowercase()
            val parts = low.split('@')
            if (parts.size == 2) {
                var local = parts[0]
                var domain = parts[1]
                if (domain == "googlemail.com") domain = "gmail.com"
                val plus = local.indexOf('+')
                if (plus > 0) local = local.substring(0, plus)
                if (domain == "gmail.com") local = local.replace(".", "")
                return "email:$local@$domain"
            }
        }
        var digits = s.filter { it.isDigit() }
        if (digits.length == 11 && digits.startsWith("1")) digits = "86$digits"
        return "phone:+$digits"
    }

    private fun normalizeGatewayBase(raw: String): String {
        val t = raw.trim().trimEnd('/')
        if (t.isBlank()) return ""
        val cleaned = t.removeSuffix("/v2/trial/v1").removeSuffix("/v2/trial")
        return if (cleaned.startsWith("http://") || cleaned.startsWith("https://")) cleaned else "https://$cleaned"
    }

    private fun updateStateLocked(transform: (TrialState) -> TrialState) {
        val next = transform(_state.value)
        _state.value = next
        runCatching {
            storeFile.parentFile?.mkdirs()
            val raw = json.encodeToString(next).toByteArray(Charsets.UTF_8)
            SolLocalCipher.writeBytesAtomically(storeFile, cipher.encrypt(raw))
        }
    }

    private fun loadPersisted(): TrialState {
        if (!storeFile.isFile) return TrialState()
        val loaded = runCatching {
            val dec = cipher.decrypt(storeFile.readBytes()).toString(Charsets.UTF_8)
            json.decodeFromString<TrialState>(dec)
        }.getOrDefault(TrialState())
        return if (loaded.gatewayUrl.isBlank()) loaded.copy(gatewayUrl = DEFAULT_TRIAL_GATEWAY_URL) else loaded
    }

    companion object {
        const val TRIAL_PROFILE_ID = "relay_sol_deepseek_trial"
        const val DEFAULT_TRIAL_GATEWAY_URL = "https://webui.67-230-181-51.sslip.io"
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    }
}
