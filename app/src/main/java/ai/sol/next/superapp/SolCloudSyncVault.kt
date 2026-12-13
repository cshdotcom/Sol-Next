/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.superapp

import ai.sol.next.SolNextApp
import ai.sol.next.core.net.SolSharedHttp
import ai.sol.next.personal.SolLocalCipher
import ai.sol.next.personal.SolMarkdownMemoryVault
import ai.sol.next.personal.SolRoutine
import ai.sol.next.personal.SolRoutineScheduler
import ai.sol.next.pet.StarPetSkin
import android.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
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
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.Credentials
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * **Sol Clean-Room WebDAV Cloud Sync Vault**
 *
 * 100% original Apache-2.0 RFC 4918 WebDAV client built directly on OkHttp
 * (`MKCOL`, `PUT`, `GET`, `PROPFIND`) — compatible with Jianguoyun (坚果云),
 * Nextcloud, OwnCloud, Alist, Synology, and any standard HTTPS WebDAV endpoint.
 *
 * Security & privacy design:
 *  - WebDAV credentials are stored hardware-encrypted via [SolLocalCipher] (Android Keystore AES-256-GCM).
 *  - Sync bundles include personal memories, custom assistants, smart routines, `.sol.md` skill recipes,
 *    and RAG document summaries — NEVER plaintext LLM API keys or payment secrets.
 */
class SolCloudSyncVault(private val app: SolNextApp) {

    @Serializable
    data class WebDavConfig(
        val endpointUrl: String = "",
        val username: String = "",
        val password: String = "",
        val vaultPassphrase: String = "",
        val remoteFolder: String = "SolNextBackup",
        val lastSyncAtMs: Long = 0L,
        val lastSyncStatus: String = "未配置",
        val requireEncryptedRestore: Boolean = true,
    )

    private val configFile = File(File(app.filesDir, "personal"), "webdav_cfg_v1.enc")
    private val cipher = SolLocalCipher("sol_webdav_vault_v1")
    private val configLock = Any()
    @Volatile private var configLoadFailed: Boolean = false
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; prettyPrint = true }
    private val http by lazy {
        SolSharedHttp.newBuilder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .writeTimeout(25, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    fun currentConfig(): WebDavConfig = synchronized(configLock) {
        if (!configFile.isFile) {
            configLoadFailed = false
            return@synchronized WebDavConfig()
        }
        runCatching {
            val plain = cipher.decrypt(configFile.readBytes()).toString(Charsets.UTF_8)
            val parsed = json.decodeFromString<WebDavConfig>(plain)
            configLoadFailed = false
            parsed
        }.getOrElse {
            // Fail closed on transient Keystore decrypt failure so saveConfig() can NEVER overwrite credentials.
            configLoadFailed = true
            WebDavConfig()
        }
    }

    fun configure(
        endpointUrl: String,
        username: String,
        password: String,
        remoteFolder: String = "SolNextBackup",
        vaultPassphrase: String = "",
    ): Pair<Boolean, String> {
        val cleanUrl = endpointUrl.trim().trimEnd('/')
        val isHttps = cleanUrl.startsWith("https://", ignoreCase = true)
        val isAllowedLocalHttp = cleanUrl.startsWith("http://", ignoreCase = true) &&
            SolCcSwitchStore.isLocalEndpoint(cleanUrl)
        if (!isHttps && !isAllowedLocalHttp) {
            return false to "为防止账号与备份在公网明文传输，远程 WebDAV 地址必须以 `https://` 开头（仅本机/局域网内网地址允许 `http://`）。"
        }
        val cleanUser = username.trim()
        val cleanPass = password.trim()
        if (cleanUser.isBlank() || cleanPass.isBlank()) {
            return false to "请同时提供 WebDAV 账号和应用密码。"
        }
        val (cfg, resolvedVaultPass) = synchronized(configLock) {
            val prev = currentConfig()
            if (configLoadFailed) {
                return false to "本地加密配置暂无法解密（Android Keystore 异常），已中止写入以保护原有 WebDAV 凭据，请稍后重试。"
            }
            val nextVaultPass = vaultPassphrase.trim().ifBlank { prev.vaultPassphrase.trim() }
            val nextCfg = WebDavConfig(
                endpointUrl = cleanUrl,
                username = cleanUser,
                password = cleanPass,
                vaultPassphrase = nextVaultPass,
                remoteFolder = remoteFolder.trim().trim('/').ifBlank { "SolNextBackup" },
                lastSyncAtMs = prev.lastSyncAtMs,
                lastSyncStatus = "已加密保存配置",
                requireEncryptedRestore = true,
            )
            saveConfig(nextCfg)
            nextCfg to nextVaultPass
        }
        val keyNote = if (resolvedVaultPass.isNotBlank()) {
            "已启用独立端到端保险库口令（与 WebDAV 登录密码完全隔离）。"
        } else {
            "⚠️ 安全提示：当前尚未设置独立保险库加密口令，将临时使用域隔离 PBKDF2 派生密钥；建议尽快调用独立口令设置，避免 WebDAV 服务端知晓备份密钥。"
        }
        return true to "已通过 Android Keystore AES-256-GCM 加密保存 WebDAV 配置（`${cfg.endpointUrl}/${cfg.remoteFolder}/`）。$keyNote 现在直接说「立刻同步到 WebDAV」即可开始备份。"
    }

    /** Sets a dedicated end-to-end vault encryption passphrase separate from the WebDAV HTTP Basic Auth password. */
    fun setVaultPassphrase(passphrase: String): Pair<Boolean, String> {
        val clean = passphrase.trim()
        if (clean.length < 8) {
            return false to "独立端到端备份口令长度至少需要 8 位字符。"
        }
        synchronized(configLock) {
            val prev = currentConfig()
            if (configLoadFailed) {
                return false to "本地加密配置暂无法解密（Android Keystore 异常），已中止写入以保护原有 WebDAV 凭据，请稍后重试。"
            }
            if (prev.password.isNotBlank() && clean == prev.password) {
                return false to "独立备份口令不能与 WebDAV 登录密码相同，请设置不同的高强度口令。"
            }
            saveConfig(prev.copy(vaultPassphrase = clean, requireEncryptedRestore = true))
        }
        return true to "✓ 已保存独立端到端加密保险库口令（与 WebDAV Basic Auth 密码完全分离）。"
    }

    /** Atomically updates sync metadata against the latest persisted config so concurrent credential edits are never clobbered. */
    private fun updateSyncStatusLocked(lastSyncAtMs: Long? = null, lastSyncStatus: String) {
        synchronized(configLock) {
            val latest = currentConfig()
            if (configLoadFailed) return
            saveConfig(
                latest.copy(
                    lastSyncAtMs = lastSyncAtMs ?: latest.lastSyncAtMs,
                    lastSyncStatus = lastSyncStatus,
                ),
            )
        }
    }

    suspend fun backupNow(): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val cfg = currentConfig()
        if (cfg.endpointUrl.isBlank() || cfg.username.isBlank()) {
            return@withContext false to "还没有配置 WebDAV。直接告诉我：`配置 WebDAV https://dav.jianguoyun.com/dav/ 账号 你的邮箱 密码 应用密码` 即可。"
        }
        val isHttps = cfg.endpointUrl.startsWith("https://", ignoreCase = true)
        val isAllowedLocalHttp = cfg.endpointUrl.startsWith("http://", ignoreCase = true) &&
            SolCcSwitchStore.isLocalEndpoint(cfg.endpointUrl)
        if (!isHttps && !isAllowedLocalHttp) {
            return@withContext false to "当前已保存的 WebDAV 地址为非加密公网 HTTP，请重新配置为 `https://` 后再同步。"
        }
        val auth = Credentials.basic(cfg.username, cfg.password)
        val folderUrl = "${cfg.endpointUrl}/${cfg.remoteFolder}"
        val fileUrl = "$folderUrl/sol-next-snapshot-v1.json"

        // Ensure remote backup folder exists (MKCOL; 201 Created or 405 Already Exists are both valid)
        runCatching {
            val mkReq = Request.Builder()
                .url("$folderUrl/")
                .method("MKCOL", ByteArray(0).toRequestBody(null))
                .header("Authorization", auth)
                .build()
            http.newCall(mkReq).execute().close()
        }.onFailure { if (it is CancellationException) throw it }

        val hasDedicatedVaultKey = cfg.vaultPassphrase.isNotBlank()
        val effectivePassphrase = if (hasDedicatedVaultKey) cfg.vaultPassphrase else cfg.password
        val kdfDomain = if (hasDedicatedVaultKey) KDF_DOMAIN_DEDICATED else KDF_DOMAIN_LEGACY_WEBDAV
        val plainBundle = buildBackupPayload()
        val encryptedEnvelope = encryptBackupEnvelope(
            plainJson = plainBundle,
            passphrase = effectivePassphrase,
            kdfDomain = kdfDomain,
        )
        val putReq = Request.Builder()
            .url(fileUrl)
            .put(encryptedEnvelope.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .header("Authorization", auth)
            .build()

        runCatching {
            http.newCall(putReq).execute().use { resp ->
                if (resp.isSuccessful) {
                    val now = System.currentTimeMillis()
                    val ts = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(now))
                    updateSyncStatusLocked(lastSyncAtMs = now, lastSyncStatus = "端到端加密备份成功 ($ts)")
                    val kb = (encryptedEnvelope.toByteArray(Charsets.UTF_8).size / 1024.0)
                    val warnSuffix = if (hasDedicatedVaultKey) {
                        ""
                    } else {
                        "\n⚠️ 提示：当前未配置独立保险库口令（正使用域隔离派生密钥），建议设置独立备份口令以实现零信任端到端隔离。"
                    }
                    true to "✓ 已通过 AES-256-GCM 端到端加密同步到 WebDAV（`${cfg.remoteFolder}/sol-next-snapshot-v1.json`，约 ${String.format(Locale.US, "%.1f", kb)} KB；含长期记忆、自定义助手、定时任务、宠物形象、技能与知识库文档，不含任何 API 密钥）。$warnSuffix"
                } else {
                    val msg = "WebDAV 返回 HTTP ${resp.code}（请检查应用密码或目录权限）。"
                    updateSyncStatusLocked(lastSyncStatus = msg)
                    false to msg
                }
            }
        }.getOrElse { err ->
            if (err is CancellationException) throw err
            val msg = "WebDAV 连接失败：${err.message ?: "网络不可达"}"
            updateSyncStatusLocked(lastSyncStatus = msg)
            false to msg
        }
    }

    suspend fun restoreNow(): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val cfg = currentConfig()
        if (cfg.endpointUrl.isBlank() || cfg.username.isBlank()) {
            return@withContext false to "还没有配置 WebDAV，请先告诉我你的 WebDAV 地址、账号和密码。"
        }
        val isHttps = cfg.endpointUrl.startsWith("https://", ignoreCase = true)
        val isAllowedLocalHttp = cfg.endpointUrl.startsWith("http://", ignoreCase = true) &&
            SolCcSwitchStore.isLocalEndpoint(cfg.endpointUrl)
        if (!isHttps && !isAllowedLocalHttp) {
            return@withContext false to "当前已保存的 WebDAV 地址为非加密公网 HTTP，请重新配置为 `https://` 后再恢复。"
        }
        val auth = Credentials.basic(cfg.username, cfg.password)
        val fileUrl = "${cfg.endpointUrl}/${cfg.remoteFolder}/sol-next-snapshot-v1.json"
        val getReq = Request.Builder()
            .url(fileUrl)
            .get()
            .header("Authorization", auth)
            .build()

        runCatching {
            http.newCall(getReq).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@withContext false to "未能在 WebDAV 读取到备份文件（HTTP ${resp.code}）。"
                }
                val contentLength = resp.body?.contentLength() ?: -1L
                if (contentLength > MAX_RESTORE_BYTES) {
                    return@withContext false to "远端备份体积超过安全上限（16 MB），已拦截恢复。"
                }
                val raw = readBoundedBody(resp.body?.byteStream(), MAX_RESTORE_BYTES)
                    ?: return@withContext false to "远端备份体积超过安全上限（16 MB），已拦截恢复。"
                val decryptedJson = decryptBackupEnvelopeStrict(raw, cfg)
                val summary = applyRestorePayload(decryptedJson)
                val now = System.currentTimeMillis()
                val ts = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(now))
                updateSyncStatusLocked(lastSyncAtMs = now, lastSyncStatus = "恢复成功 ($ts)")
                true to "✓ 已从 WebDAV 恢复数据：$summary"
            }
        }.getOrElse { err ->
            if (err is CancellationException) throw err
            false to "从 WebDAV 恢复失败：${err.message ?: "解密失败或网络异常"}"
        }
    }

    private fun readBoundedBody(input: java.io.InputStream?, maxBytes: Int): String? {
        if (input == null) return ""
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8 * 1024)
        var total = 0
        input.use { stream ->
            while (true) {
                val n = stream.read(buf)
                if (n < 0) break
                total += n
                if (total > maxBytes) return null
                out.write(buf, 0, n)
            }
        }
        return String(out.toByteArray(), Charsets.UTF_8)
    }

    fun statusSummary(): String {
        val cfg = currentConfig()
        if (cfg.endpointUrl.isBlank()) {
            return "WebDAV 云同步尚未配置。直接说：`配置 WebDAV https://dav.jianguoyun.com/dav/ 账号 xxx 密码 yyy` 即可启用（支持坚果云、Nextcloud、Alist 等）。"
        }
        val lastStr = if (cfg.lastSyncAtMs > 0L) {
            SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(cfg.lastSyncAtMs))
        } else {
            "尚未执行首次同步"
        }
        val vaultKeyLabel = if (cfg.vaultPassphrase.isNotBlank()) "独立端到端口令（已隔离）" else "域隔离派生（建议设置独立口令）"
        return "WebDAV 云同步已就绪\n- 服务地址：`${cfg.endpointUrl}/${cfg.remoteFolder}/`\n- 账号：`${cfg.username}`\n- 加密策略：$vaultKeyLabel · 强制拦截明文降级恢复\n- 最近同步：$lastStr（${cfg.lastSyncStatus}）\n直接说「备份到 WebDAV」或「从 WebDAV 恢复」即可操作。"
    }

    private fun buildBackupPayload(): String {
        val facts = app.personalTwin.encryptedFactsStore.facts.value
        val personasRaw = app.personaAssistants.exportSnapshotJson()
        val skills = app.skillRecipes.listRecipes().filterNot { it.builtIn }
        val ragDocs = app.localRag.listDocuments()
        val routines = app.routineStore.routines.value
        val mdMem = app.markdownMemory.exportBundleMap()
        val pet = app.starPet.state.value

        val root = buildJsonObject {
            put("schema", "sol-next-sync-v2")
            put("exportedAtMs", System.currentTimeMillis())
            put("facts", buildJsonArray {
                facts.forEach { f ->
                    add(buildJsonObject {
                        put("id", f.id)
                        put("category", f.category)
                        put("fact", f.fact)
                    })
                }
            })
            put("personasJson", personasRaw)
            put("markdownMemory", buildJsonObject {
                mdMem.forEach { (k, v) -> put(k, v) }
            })
            put("pet", buildJsonObject {
                put("name", pet.name)
                put("skinId", pet.skin.id)
            })
            put("routines", buildJsonArray {
                routines.forEach { rt ->
                    add(buildJsonObject {
                        put("id", rt.id)
                        put("title", rt.title)
                        put("prompt", rt.prompt)
                        put("hour", rt.hour)
                        put("minute", rt.minute)
                        put("repeatDaily", rt.repeatDaily)
                        put("enabled", rt.enabled)
                        put("mode", rt.mode)
                        put("intervalMinutes", rt.intervalMinutes)
                        put("targetDays", rt.targetDays)
                        put("completedRuns", rt.completedRuns)
                        put("completedDays", rt.completedDays)
                        put("lastCreditDay", rt.lastCreditDay)
                        put("checkpointMemory", rt.checkpointMemory)
                        put("lastRunMs", rt.lastRunMs)
                        put("lastSuccessMs", rt.lastSuccessMs)
                        put("lastSummary", rt.lastSummary)
                        put("createdAtMs", rt.createdAtMs)
                        put("consecutiveFailures", rt.consecutiveFailures)
                        put("nextTriggerAtMs", rt.nextTriggerAtMs)
                        put("lastAttemptMs", rt.lastAttemptMs)
                        put("retryCount", rt.retryCount)
                    })
                }
            })
            put("customSkills", buildJsonArray {
                skills.forEach { s ->
                    val mdPair = app.skillRecipes.exportRecipeMarkdown(s.id)
                    add(buildJsonObject {
                        put("id", s.id)
                        put("icon", s.icon)
                        put("title", s.title)
                        put("subtitle", s.subtitle)
                        put("category", s.category)
                        put("badge", s.badge)
                        put("recommendedMode", s.recommendedMode)
                        put("usesVirtualScreen", s.usesVirtualScreen)
                        put("readOnlySafe", s.readOnlySafe)
                        put("promptTemplate", s.promptTemplate)
                        put("author", s.author)
                        if (mdPair != null) put("markdown", mdPair.second)
                    })
                }
            })
            put("ragDocs", buildJsonArray {
                ragDocs.forEach { doc ->
                    add(buildJsonObject {
                        put("title", doc.title)
                        put("sourceKind", doc.sourceKind)
                        put("charCount", doc.charCount)
                        put("addedAtMs", doc.addedAtMs)
                        put("chunks", buildJsonArray {
                            doc.chunks.forEach { c -> add(JsonPrimitive(c)) }
                        })
                        put("content", doc.chunks.joinToString("\n"))
                    })
                }
            })
            put("ragDocsCount", ragDocs.size)
        }
        return root.toString()
    }

    private fun applyRestorePayload(raw: String): String {
        val root = json.parseToJsonElement(raw).jsonObject
        val localBundleBefore = app.markdownMemory.exportBundleMap()
        val existingFacts = app.personalTwin.encryptedFactsStore.facts.value.map { it.fact.trim() }.toMutableSet()

        var factsCount = 0
        (root["facts"] as? JsonArray)?.forEach { el ->
            val obj = runCatching { el.jsonObject }.getOrNull() ?: return@forEach
            val fact = (obj["fact"] as? JsonPrimitive)?.contentOrNull.orEmpty().trim()
            val cat = (obj["category"] as? JsonPrimitive)?.contentOrNull.orEmpty().ifBlank { "偏好" }
            if (fact.isNotBlank()) {
                if (existingFacts.add(fact)) {
                    runCatching { app.personalTwin.encryptedFactsStore.addFact(fact, cat) }
                }
                factsCount++
            }
        }
        val personasJson = (root["personasJson"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        val personasCount = if (personasJson.isNotBlank()) app.personaAssistants.importSnapshotJson(personasJson) else 0

        // Preserve handwritten local & backup Markdown notes (SOUL/USER/TODAY merged line-by-line, MEMORY delimited)
        val restoredMemMap = (root["markdownMemory"] as? JsonObject)?.entries?.mapNotNull { (k, v) ->
            (v as? JsonPrimitive)?.contentOrNull?.let { k to it }
        }?.toMap().orEmpty()
        if (restoredMemMap.isNotEmpty() || factsCount > 0) {
            val mergedMap = LinkedHashMap<String, String>()
            restoredMemMap["SOUL.md"]?.takeIf { it.isNotBlank() }?.let { mergedMap["SOUL.md"] = it }
            restoredMemMap["USER.md"]?.takeIf { it.isNotBlank() }?.let { mergedMap["USER.md"] = it }
            restoredMemMap["TODAY.md"]?.takeIf { it.isNotBlank() }?.let { mergedMap["TODAY.md"] = it }
            restoredMemMap["TODAY_DATE"]?.takeIf { it.isNotBlank() }?.let { mergedMap["TODAY_DATE"] = it }
            val mergedMemory = mergeMemoryMarkdownPreservingHandwritten(
                localMemory = localBundleBefore["MEMORY.md"].orEmpty(),
                backupMemory = restoredMemMap["MEMORY.md"].orEmpty(),
                facts = app.personalTwin.encryptedFactsStore.facts.value.map { it.category to it.fact },
            )
            if (mergedMemory.isNotBlank()) {
                mergedMap["MEMORY.md"] = mergedMemory
            }
            if (mergedMap.isNotEmpty()) {
                app.markdownMemory.importBundleMap(mergedMap)
            }
        }

        // Restore pet skin FIRST, then custom pet name (so setSkin doesn't override a custom name)
        (root["pet"] as? JsonObject)?.let { petObj ->
            (petObj["skinId"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }?.let { skinId ->
                app.starPet.setSkin(StarPetSkin.fromId(skinId))
            }
            (petObj["name"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }?.let { app.starPet.rename(it) }
        }

        // Restore routines (including multi-day progress & checkpoint fields) & reschedule AlarmManager alarms
        var routinesCount = 0
        (root["routines"] as? JsonArray)?.forEach { el ->
            val obj = runCatching { el.jsonObject }.getOrNull() ?: return@forEach
            val id = (obj["id"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            val title = (obj["title"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            val prompt = (obj["prompt"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            val hour = (obj["hour"] as? JsonPrimitive)?.intOrNull ?: 8
            val minute = (obj["minute"] as? JsonPrimitive)?.intOrNull ?: 0
            if (prompt.isNotBlank()) {
                val rt = SolRoutine(
                    id = id,
                    title = title,
                    prompt = prompt,
                    hour = hour.coerceIn(0, 23),
                    minute = minute.coerceIn(0, 59),
                    repeatDaily = (obj["repeatDaily"] as? JsonPrimitive)?.booleanOrNull ?: true,
                    enabled = (obj["enabled"] as? JsonPrimitive)?.booleanOrNull ?: true,
                    lastRunMs = (obj["lastRunMs"] as? JsonPrimitive)?.longOrNull ?: 0L,
                    lastSummary = (obj["lastSummary"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                    mode = (obj["mode"] as? JsonPrimitive)?.contentOrNull.orEmpty().ifBlank { SolRoutine.MODE_SCHEDULE },
                    intervalMinutes = (obj["intervalMinutes"] as? JsonPrimitive)?.intOrNull ?: 0,
                    targetDays = (obj["targetDays"] as? JsonPrimitive)?.intOrNull ?: 0,
                    completedDays = ((obj["completedDays"] as? JsonPrimitive)?.intOrNull
                        ?: (obj["completedRuns"] as? JsonPrimitive)?.intOrNull ?: 0).coerceAtLeast(0),
                    lastCreditDay = (obj["lastCreditDay"] as? JsonPrimitive)?.longOrNull ?: Long.MIN_VALUE,
                    completedRuns = ((obj["completedRuns"] as? JsonPrimitive)?.intOrNull ?: 0).coerceAtLeast(0),
                    checkpointMemory = (obj["checkpointMemory"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                    consecutiveFailures = ((obj["consecutiveFailures"] as? JsonPrimitive)?.intOrNull ?: 0).coerceAtLeast(0),
                    lastSuccessMs = (obj["lastSuccessMs"] as? JsonPrimitive)?.longOrNull ?: 0L,
                    createdAtMs = (obj["createdAtMs"] as? JsonPrimitive)?.longOrNull ?: 0L,
                    nextTriggerAtMs = (obj["nextTriggerAtMs"] as? JsonPrimitive)?.longOrNull ?: 0L,
                    lastAttemptMs = (obj["lastAttemptMs"] as? JsonPrimitive)?.longOrNull ?: 0L,
                    retryCount = ((obj["retryCount"] as? JsonPrimitive)?.intOrNull ?: 0).coerceAtLeast(0),
                )
                if (app.routineStore.upsert(rt) is ai.sol.next.personal.SolRoutineStore.UpsertResult.Saved) {
                    routinesCount++
                }
            }
        }
        if (routinesCount > 0) {
            runCatching { SolRoutineScheduler.rescheduleAll(app, app.routineStore.routines.value) }
        }

        // Restore custom skills losslessly (structured JSON first, fallback to legacy .sol.md) with deduplication
        var skillsCount = 0
        (root["customSkills"] as? JsonArray)?.forEach { el ->
            val obj = runCatching { el.jsonObject }.getOrNull() ?: return@forEach
            val structuredTitle = (obj["title"] as? JsonPrimitive)?.contentOrNull.orEmpty().trim()
            val structuredPrompt = (obj["promptTemplate"] as? JsonPrimitive)?.contentOrNull.orEmpty().trim()
            if (structuredTitle.isNotBlank() && structuredPrompt.isNotBlank()) {
                val rec = SolSkillRecipeHub.SkillRecipe(
                    id = (obj["id"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                    icon = (obj["icon"] as? JsonPrimitive)?.contentOrNull.orEmpty().ifBlank { "🧩" },
                    title = structuredTitle,
                    subtitle = (obj["subtitle"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                    category = (obj["category"] as? JsonPrimitive)?.contentOrNull.orEmpty().ifBlank { "custom" },
                    badge = (obj["badge"] as? JsonPrimitive)?.contentOrNull.orEmpty().ifBlank { "云端恢复" },
                    recommendedMode = (obj["recommendedMode"] as? JsonPrimitive)?.contentOrNull.orEmpty().ifBlank { "auto" },
                    usesVirtualScreen = (obj["usesVirtualScreen"] as? JsonPrimitive)?.booleanOrNull ?: false,
                    readOnlySafe = (obj["readOnlySafe"] as? JsonPrimitive)?.booleanOrNull ?: true,
                    promptTemplate = structuredPrompt,
                    author = (obj["author"] as? JsonPrimitive)?.contentOrNull.orEmpty().ifBlank { "User" },
                    builtIn = false,
                )
                if (app.skillRecipes.upsertCustomRecipe(rec)) skillsCount++
            } else {
                val md = (obj["markdown"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                if (md.isNotBlank() && app.skillRecipes.importFromMarkdownOrDeepLink(md).first) {
                    skillsCount++
                }
            }
        }

        // Restore RAG documents/notes losslessly (prefer exact chunks array, fallback to full content)
        var ragCount = 0
        (root["ragDocs"] as? JsonArray)?.forEach { el ->
            val obj = runCatching { el.jsonObject }.getOrNull() ?: return@forEach
            val title = (obj["title"] as? JsonPrimitive)?.contentOrNull.orEmpty().trim()
            val sourceKind = (obj["sourceKind"] as? JsonPrimitive)?.contentOrNull.orEmpty().ifBlank { "note" }
            val chunkList = (obj["chunks"] as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { s -> s.isNotEmpty() } }
                .orEmpty()
            val charCount = (obj["charCount"] as? JsonPrimitive)?.intOrNull ?: 0
            val addedAtMs = (obj["addedAtMs"] as? JsonPrimitive)?.longOrNull ?: System.currentTimeMillis()
            if (title.isNotBlank() && chunkList.isNotEmpty()) {
                runCatching {
                    app.localRag.restoreDocument(
                        title = title,
                        sourceKind = sourceKind,
                        chunks = chunkList,
                        charCount = charCount,
                        addedAtMs = addedAtMs,
                    )
                }
                ragCount++
            } else {
                val content = (obj["content"] as? JsonPrimitive)?.contentOrNull.orEmpty().trim()
                if (title.isNotBlank() && content.isNotBlank()) {
                    runCatching { app.localRag.addNote(title = title, rawText = content, sourceKind = sourceKind) }
                    ragCount++
                }
            }
        }

        return "长期记忆 $factsCount 条、自定义助手 $personasCount 个、定时任务 $routinesCount 项、自定义技能 $skillsCount 项、知识库文档 $ragCount 篇。"
    }

    private fun mergeMemoryMarkdownPreservingHandwritten(
        localMemory: String,
        backupMemory: String,
        facts: List<Pair<String, String>>,
    ): String {
        val factLineSet = facts.map { "- ${it.second.trim()}" }.toSet()
        val seenCustomLines = LinkedHashSet<String>()
        fun collectHandwritten(md: String) {
            for (line in md.lines()) {
                val t = line.trim()
                if (t.isBlank()) continue
                if (t == SolMarkdownMemoryVault.AUTO_FACTS_START || t == SolMarkdownMemoryVault.AUTO_FACTS_END) continue
                if (t.startsWith("# MEMORY.md") || t.startsWith("> 透明可审计") || t.startsWith("- 暂无长期记忆")) continue
                if (t.startsWith("## ") && facts.any { it.first == t.removePrefix("## ").trim() }) continue
                if (t in factLineSet) continue
                seenCustomLines.add(line)
            }
        }
        collectHandwritten(localMemory)
        collectHandwritten(backupMemory)

        val sb = StringBuilder()
        sb.append("# MEMORY.md — 长期记忆\n\n> 透明可审计的个人长期记忆（敏感证件/密码/密钥已自动脱敏）。直接对我说「记住…」或「忘掉…」即可增删。\n\n")
        sb.append(SolMarkdownMemoryVault.AUTO_FACTS_START).append("\n")
        if (facts.isEmpty()) {
            sb.append("- 暂无长期记忆，聊天时随时说「记住我喜欢…」即可记录。\n")
        } else {
            facts.groupBy { it.first }.entries.forEachIndexed { idx, (cat, items) ->
                if (idx > 0) sb.append("\n")
                sb.append("## ").append(cat).append("\n")
                items.forEach { sb.append("- ").append(it.second).append("\n") }
            }
        }
        sb.append(SolMarkdownMemoryVault.AUTO_FACTS_END).append("\n")
        if (seenCustomLines.isNotEmpty()) {
            sb.append("\n")
            if (seenCustomLines.none { it.trim().startsWith("## ") }) {
                sb.append("## 手写补充笔记\n")
            }
            seenCustomLines.forEach { sb.append(it).append("\n") }
        }
        return sb.toString().trimEnd() + "\n"
    }

    private fun encryptBackupEnvelope(
        plainJson: String,
        passphrase: String,
        kdfDomain: String,
    ): String {
        val rng = SecureRandom()
        val salt = ByteArray(16).also { rng.nextBytes(it) }
        val iv = ByteArray(12).also { rng.nextBytes(it) }
        val key = deriveAesKey(passphrase, salt, PBKDF2_ITERATIONS, domainContext = kdfDomain)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
        val aad = "$ENCRYPTED_ENVELOPE_SCHEMA_V3|$kdfDomain".toByteArray(Charsets.UTF_8)
        c.updateAAD(aad)
        val ct = c.doFinal(plainJson.toByteArray(Charsets.UTF_8))
        return buildJsonObject {
            put("schema", ENCRYPTED_ENVELOPE_SCHEMA_V3)
            put("alg", "AES-256-GCM")
            put("kdf", "PBKDF2WithHmacSHA256")
            put("kdfDomain", kdfDomain)
            put("iter", PBKDF2_ITERATIONS)
            put("salt", Base64.encodeToString(salt, Base64.NO_WRAP))
            put("iv", Base64.encodeToString(iv, Base64.NO_WRAP))
            put("ct", Base64.encodeToString(ct, Base64.NO_WRAP))
        }.toString()
    }

    /**
     * Strictly verifies and decrypts an authenticated AES-256-GCM backup envelope.
     * BLOCKS plaintext restore downgrade whenever an encrypted backup is expected!
     */
    private fun decryptBackupEnvelopeStrict(raw: String, cfg: WebDavConfig): String {
        val obj = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull()
            ?: throw SecurityException("安全拦截：远端备份不是有效的加密 JSON 封包。")
        val schema = (obj["schema"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        val isV3 = schema == ENCRYPTED_ENVELOPE_SCHEMA_V3
        val isV2 = schema == ENCRYPTED_ENVELOPE_SCHEMA_V2
        if (!isV3 && !isV2) {
            throw SecurityException("安全拦截：远端备份未经过 AES-256-GCM 端到端加密（已阻止明文降级恢复攻击）。")
        }
        val saltB64 = (obj["salt"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        val ivB64 = (obj["iv"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        val ctB64 = (obj["ct"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        val iter = ((obj["iter"] as? JsonPrimitive)?.intOrNull ?: PBKDF2_ITERATIONS).coerceIn(10_000, 600_000)
        if (saltB64.isBlank() || ivB64.isBlank() || ctB64.isBlank()) {
            throw IllegalArgumentException("加密备份包缺少必要字段")
        }
        val salt = Base64.decode(saltB64, Base64.DEFAULT)
        val iv = Base64.decode(ivB64, Base64.DEFAULT)
        val ct = Base64.decode(ctB64, Base64.DEFAULT)

        val hasDedicatedVaultKey = cfg.vaultPassphrase.isNotBlank()
        if (isV3) {
            val kdfDomain = (obj["kdfDomain"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            if (kdfDomain == KDF_DOMAIN_DEDICATED && !hasDedicatedVaultKey) {
                throw SecurityException("该云端备份使用独立端到端保险库口令加密，请先配置相同的独立口令后再恢复。")
            }
            if (hasDedicatedVaultKey && kdfDomain != KDF_DOMAIN_DEDICATED) {
                throw SecurityException("安全策略禁止在已设置独立保险库口令时回退使用 WebDAV Basic Auth 密码解密。")
            }
            val passphrase = if (hasDedicatedVaultKey) cfg.vaultPassphrase else cfg.password
            val key = deriveAesKey(passphrase, salt, iter, domainContext = kdfDomain)
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
            c.updateAAD("$ENCRYPTED_ENVELOPE_SCHEMA_V3|$kdfDomain".toByteArray(Charsets.UTF_8))
            return c.doFinal(ct).toString(Charsets.UTF_8)
        } else {
            // Legacy v2 encrypted envelope: never silently reuse HTTP Basic Auth password when a separate vault passphrase is configured
            if (hasDedicatedVaultKey) {
                throw SecurityException("已配置独立保险库口令，拒绝静默回退使用 WebDAV 登录密码解密旧版 v2 备份；请先重新执行加密备份。")
            }
            val key = deriveAesKey(cfg.password, salt, iter, domainContext = "")
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
            return c.doFinal(ct).toString(Charsets.UTF_8)
        }
    }

    private fun deriveAesKey(
        passphrase: String,
        salt: ByteArray,
        iterations: Int,
        domainContext: String,
    ): SecretKeySpec {
        val effectiveSalt = if (domainContext.isNotBlank()) {
            val domBytes = domainContext.toByteArray(Charsets.UTF_8)
            ByteArray(domBytes.size + 1 + salt.size).also { out ->
                System.arraycopy(domBytes, 0, out, 0, domBytes.size)
                out[domBytes.size] = 0x3A.toByte() // ':' domain separator
                System.arraycopy(salt, 0, out, domBytes.size + 1, salt.size)
            }
        } else {
            salt
        }
        val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        val spec = PBEKeySpec(passphrase.toCharArray(), effectiveSalt, iterations, 256)
        val bytes = factory.generateSecret(spec).encoded
        spec.clearPassword()
        return SecretKeySpec(bytes, "AES")
    }

    private fun saveConfig(cfg: WebDavConfig) {
        synchronized(configLock) {
            if (configLoadFailed) return
            runCatching {
                val enc = cipher.encrypt(json.encodeToString(cfg).toByteArray(Charsets.UTF_8))
                SolLocalCipher.writeBytesAtomically(configFile, enc)
            }
        }
    }

    companion object {
        private const val ENCRYPTED_ENVELOPE_SCHEMA_V2 = "sol-next-sync-enc-v2"
        private const val ENCRYPTED_ENVELOPE_SCHEMA_V3 = "sol-next-sync-enc-v3"
        private const val KDF_DOMAIN_DEDICATED = "sol-next-e2e-vault-dedicated-v3"
        private const val KDF_DOMAIN_LEGACY_WEBDAV = "sol-next-e2e-vault-webdav-derived-v3"
        private const val PBKDF2_ITERATIONS = 120_000
        private const val MAX_RESTORE_BYTES = 16 * 1024 * 1024
    }
}
