/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.superapp

import ai.sol.next.personal.SolLocalCipher
import android.content.Context
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.io.File
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.Locale
import java.util.UUID

/**
 * Companion CC-Switch Ecosystem Store managing:
 * 1. **MCP Servers** ([McpServerEntry]) + built-in [MCP_TEMPLATES] + safe Codex `config.toml` sync.
 * 2. **Prompts / System Presets** ([PromptPresetEntry]) + built-in [PROMPT_DEFAULTS] + single-active toggle.
 * 3. **Local Skills Inspector & Quick Creator** ([LocalSkillEntry]) with strict path-traversal defense.
 * 4. **Redacted JSON Backup & Restore** ([exportExtrasJson] / [importExtrasJson]).
 *
 * Persisted atomically and encrypted at rest via AES-256-GCM ([SolLocalCipher]) inside
 * `filesDir/config/ccswitch_extras_v1.json`.
 */
class SolCcSwitchExtrasStore internal constructor(
    filesDir: File,
) {
    private val storeFile: File = File(File(filesDir, "config"), STORE_FILE_NAME)

    constructor(context: Context) : this(
        filesDir = (context.applicationContext ?: context).filesDir,
    )

    @Serializable
    data class McpServerEntry(
        val id: String,
        val name: String,
        val transport: String = TRANSPORT_STDIO, // stdio | http | sse
        val command: String = "",
        val args: List<String> = emptyList(),
        val url: String = "",
        val env: Map<String, String> = emptyMap(),
        val enabled: Boolean = true,
        val description: String = "",
        val descriptionEn: String = "",
        val headers: Map<String, String> = emptyMap(),
    )

    @Serializable
    data class ExtrasImportResult(
        val ok: Boolean,
        val importedMcpCount: Int,
        val importedPromptCount: Int,
        val skippedCount: Int,
        val failedCount: Int,
        val message: String,
        val abortedCount: Int = 0,
    )

    @Serializable
    data class PromptPresetEntry(
        val id: String,
        val name: String,
        val nameEn: String = "",
        val content: String,
        val description: String = "",
        val descriptionEn: String = "",
        val enabled: Boolean = false,
        val builtIn: Boolean = false,
    )

    @Serializable
    data class LocalSkillEntry(
        val slug: String,
        val name: String,
        val description: String,
        val skillDirPath: String,
        val skillFilePath: String,
        val rootPath: String,
        val sizeBytes: Long = 0L,
        val lastModifiedMs: Long = 0L,
    )

    @Serializable
    data class ExtrasState(
        val mcpServers: List<McpServerEntry> = emptyList(),
        val prompts: List<PromptPresetEntry> = PROMPT_DEFAULTS,
        val activePromptId: String = "",
    )

    @Serializable
    private data class ExtrasBackupPayload(
        val version: Int = 1,
        val mcpServers: List<McpServerEntry> = emptyList(),
        val prompts: List<PromptPresetEntry> = emptyList(),
        val activePromptId: String = "",
    )

    private val lock = Any()
    private val cipher = SolLocalCipher("sol-next-ccswitch-extras-v1-aes")
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; prettyPrint = true }
    @Volatile private var loadFailed: Boolean = false
    private var loadGen: Long = 0L
    internal var backupTimestampProvider: () -> Long = { System.currentTimeMillis() }

    private val _storageLoadGeneration = MutableStateFlow(0L)
    val storageLoadGeneration: StateFlow<Long> = _storageLoadGeneration.asStateFlow()

    private val _lastPersistError = MutableStateFlow<String?>(null)
    val lastPersistError: StateFlow<String?> = _lastPersistError.asStateFlow()

    private val _state = MutableStateFlow(loadInitial())
    val state: StateFlow<ExtrasState> = _state.asStateFlow()

    // ── Storage Health / Recovery ────────────────────────────────────────────────────────────

    fun isStorageLoadFailed(): Boolean = loadFailed

    fun retryLoadFromDisk(): Boolean = synchronized(lock) {
        if (!loadFailed) return@synchronized true
        val reloaded = loadInitial()
        if (!loadFailed) {
            _lastPersistError.value = null
            _state.value = reloaded
            true
        } else {
            false
        }
    }

    /**
     * Safely resets corrupted storage ONLY when still in [loadFailed] state (and matching
     * [expectedGeneration] if provided), copying the original file to a timestamped `.corrupt.<ts>.bak`
     * backup before replacing it with a freshly persisted empty state.
     */
    fun resetCorruptedStorageChecked(expectedGeneration: Long? = null): Boolean = synchronized(lock) {
        if (!loadFailed) return@synchronized false
        if (expectedGeneration != null && expectedGeneration != loadGen) return@synchronized false
        if (storeFile.exists()) {
            val backupFile = File(storeFile.parentFile, "${storeFile.name}.corrupt.${backupTimestampProvider()}.bak")
            val backupOk = runCatching {
                if (!storeFile.isFile || backupFile.isDirectory) return@runCatching false
                val expectedLength = storeFile.length()
                Files.copy(storeFile.toPath(), backupFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
                val verified = backupFile.isFile && backupFile.length() == expectedLength
                if (!verified && backupFile.isFile) {
                    runCatching { backupFile.delete() }
                }
                verified
            }.getOrDefault(false)
            if (!backupOk) {
                _lastPersistError.value = BACKUP_BEFORE_RESET_FAILED_ERROR
                logWarn("Extras corrupted storage reset aborted: failed to back up original file")
                return@synchronized false
            }
        }
        val freshState = ExtrasState(
            mcpServers = emptyList(),
            prompts = PROMPT_DEFAULTS.map { it.copy(enabled = false) },
            activePromptId = "",
        )
        val persisted = runCatching {
            val encoded = json.encodeToString(freshState)
            val enc = cipher.encryptStringToBase64(encoded)
            if (enc.isBlank()) throw IllegalStateException("Blank KeyStore ciphertext")
            val wire = "$ENC_PREFIX$enc"
            SolLocalCipher.writeBytesAtomically(storeFile, wire.toByteArray(Charsets.UTF_8))
            true
        }.getOrElse { err ->
            val msg = err.message?.ifBlank { err.javaClass.simpleName } ?: "Extras reset persistence failed"
            _lastPersistError.value = msg
            logWarn("Extras corrupted storage reset failed: $msg")
            false
        }
        if (!persisted) return@synchronized false
        loadFailed = false
        loadGen++
        _storageLoadGeneration.value = loadGen
        _lastPersistError.value = null
        _state.value = freshState
        true
    }

    fun resetCorruptedStorage() {
        resetCorruptedStorageChecked(expectedGeneration = null)
    }

    // ── 1. MCP Servers CRUD + Codex config.toml Sync ─────────────────────────────────────────

    fun listMcpServers(): List<McpServerEntry> = _state.value.mcpServers

    /**
     * Exclusively creates a new MCP server.
     * - If [entry.id] is blank, generates a unique non-colliding ID (e.g. `mcp_server`, `mcp_server_2`)
     *   so non-ASCII names (e.g. `搜索` / `日历`) never silently collide.
     * - If [entry.id] is non-blank, normalizes it and rejects with [IllegalArgumentException] when
     *   an entry with that normalized ID already exists.
     */
    fun createMcpServer(entry: McpServerEntry): Result<McpServerEntry> = synchronized(lock) {
        if (loadFailed) {
            _lastPersistError.value = STORAGE_FAILED_WRITE_ERROR
            return@synchronized Result.failure(IllegalStateException(STORAGE_FAILED_WRITE_ERROR))
        }
        val cur = _state.value
        val existingIds = cur.mcpServers.map { normalizeMcpCollisionKey(it.id) }.toSet()
        val rawId = entry.id.trim()
        val safeId = if (rawId.isEmpty()) {
            val baseRaw = if (entry.name.isNotBlank()) sanitizeMcpEntryId(entry.name) else "mcp_server"
            val baseSafe = if (baseRaw == RESERVED_SOL_BRIDGE_ID) "ccswitch_$RESERVED_SOL_BRIDGE_ID" else baseRaw
            allocateUniqueEntryId(baseSafe, existingIds)
        } else {
            val normRaw = sanitizeMcpEntryId(rawId)
            val normId = if (normRaw == RESERVED_SOL_BRIDGE_ID) "ccswitch_$RESERVED_SOL_BRIDGE_ID" else normRaw
            val normKey = normalizeMcpCollisionKey(normId)
            if (cur.mcpServers.any { normalizeMcpCollisionKey(it.id) == normKey }) {
                return@synchronized Result.failure(IllegalArgumentException("MCP server already exists: $normId"))
            }
            normId
        }
        val cleanEntry = normalizeMcpEntry(entry, safeId)
        val candidate = cur.copy(mcpServers = cur.mcpServers + cleanEntry)
        if (!persistLocked(candidate)) {
            return@synchronized Result.failure(
                IllegalStateException(_lastPersistError.value ?: "Failed to persist MCP server"),
            )
        }
        _state.value = candidate
        Result.success(cleanEntry)
    }

    /**
     * Updates an existing MCP server while keeping [originalId] immutable so editing can never
     * silently overwrite another server.
     */
    fun updateMcpServer(originalId: String, entry: McpServerEntry): Result<McpServerEntry> = synchronized(lock) {
        if (loadFailed) {
            _lastPersistError.value = STORAGE_FAILED_WRITE_ERROR
            return@synchronized Result.failure(IllegalStateException(STORAGE_FAILED_WRITE_ERROR))
        }
        val targetId = originalId.trim()
        val cur = _state.value
        if (targetId.isEmpty() || cur.mcpServers.none { it.id == targetId }) {
            return@synchronized Result.failure(NoSuchElementException("MCP server not found: $targetId"))
        }
        val targetKey = normalizeMcpCollisionKey(targetId)
        if (cur.mcpServers.any { it.id != targetId && normalizeMcpCollisionKey(it.id) == targetKey }) {
            return@synchronized Result.failure(
                IllegalArgumentException("MCP server ID collides with existing entry: $targetId"),
            )
        }
        val cleanEntry = normalizeMcpEntry(entry, targetId)
        val updated = cur.mcpServers.map { if (it.id == targetId) cleanEntry else it }
        val candidate = cur.copy(mcpServers = updated)
        if (!persistLocked(candidate)) {
            return@synchronized Result.failure(
                IllegalStateException(_lastPersistError.value ?: "Failed to persist MCP server"),
            )
        }
        _state.value = candidate
        Result.success(cleanEntry)
    }

    fun upsertMcpServer(entry: McpServerEntry): McpServerEntry? = synchronized(lock) {
        upsertMcpServerLocked(entry)
    }

    private fun upsertMcpServerLocked(entry: McpServerEntry): McpServerEntry? {
        if (loadFailed) {
            _lastPersistError.value = STORAGE_FAILED_WRITE_ERROR
            return null
        }
        val cur = _state.value
        val existingIds = cur.mcpServers.map { normalizeMcpCollisionKey(it.id) }.toSet()
        val rawId = entry.id.trim()
        val safeId = if (rawId.isEmpty()) {
            val baseRaw = if (entry.name.isNotBlank()) sanitizeMcpEntryId(entry.name) else "mcp_server"
            val baseSafe = if (baseRaw == RESERVED_SOL_BRIDGE_ID) "ccswitch_$RESERVED_SOL_BRIDGE_ID" else baseRaw
            allocateUniqueEntryId(baseSafe, existingIds)
        } else {
            val candidateId = sanitizeMcpEntryId(rawId)
            if (candidateId == RESERVED_SOL_BRIDGE_ID) "ccswitch_$RESERVED_SOL_BRIDGE_ID" else candidateId
        }
        val safeKey = normalizeMcpCollisionKey(safeId)
        val cleanEntry = normalizeMcpEntry(entry, safeId)
        val existingMatch = cur.mcpServers.firstOrNull {
            it.id == safeId || normalizeMcpCollisionKey(it.id) == safeKey
        }
        val updated = if (existingMatch != null) {
            cur.mcpServers.map { if (it.id == existingMatch.id) cleanEntry else it }
        } else {
            cur.mcpServers + cleanEntry
        }
        val candidate = cur.copy(mcpServers = updated)
        if (!persistLocked(candidate)) return null
        _state.value = candidate
        return cleanEntry
    }

    private fun normalizeMcpEntry(entry: McpServerEntry, finalId: String): McpServerEntry {
        val normTransport = normalizeTransport(entry.transport)
        val cleanEnv = LinkedHashMap<String, String>()
        entry.env.forEach { (k, v) ->
            val cleanKey = k.trim()
            if (cleanKey.isNotEmpty()) cleanEnv[cleanKey] = v
        }
        val cleanHeaders = LinkedHashMap<String, String>()
        entry.headers.forEach { (k, v) ->
            val cleanKey = k.trim()
            if (cleanKey.isNotEmpty()) cleanHeaders[cleanKey] = v
        }
        return entry.copy(
            id = finalId,
            name = entry.name.trim().ifBlank { finalId },
            transport = normTransport,
            command = entry.command.trim(),
            args = entry.args.toList(),
            url = entry.url.trim(),
            env = cleanEnv,
            description = entry.description.trim(),
            descriptionEn = entry.descriptionEn.trim(),
            headers = cleanHeaders,
        )
    }

    private fun allocateUniqueEntryId(baseId: String, existingCollisionKeys: Set<String>): String {
        val maxLen = MAX_MCP_ENTRY_ID_LENGTH
        val base = sanitizeTomlMcpId(baseId)
        if (normalizeMcpCollisionKey(base) !in existingCollisionKeys) return base
        for (idx in 2..MAX_UNIQUE_ID_SEQUENTIAL_ATTEMPTS) {
            val suffix = "_$idx"
            val prefixLen = (maxLen - suffix.length).coerceAtLeast(1)
            val prefix = base.take(prefixLen).trimEnd('_', '-').ifEmpty { "m" }
            val rawCandidate = "$prefix$suffix"
            val candidate = if (rawCandidate == RESERVED_SOL_BRIDGE_ID) "ccswitch_$rawCandidate" else rawCandidate
            if (candidate.length <= maxLen && normalizeMcpCollisionKey(candidate) !in existingCollisionKeys) {
                return candidate
            }
        }
        repeat(MAX_UNIQUE_ID_RANDOM_ATTEMPTS) {
            val suffix = "_" + UUID.randomUUID().toString().replace("-", "").take(8)
            val prefixLen = (maxLen - suffix.length).coerceAtLeast(1)
            val prefix = base.take(prefixLen).trimEnd('_', '-').ifEmpty { "m" }
            val candidate = "$prefix$suffix"
            if (candidate.length <= maxLen && normalizeMcpCollisionKey(candidate) !in existingCollisionKeys) {
                return candidate
            }
        }
        return "mcp_" + UUID.randomUUID().toString().replace("-", "").take(12)
    }

    /**
     * Idempotently installs a built-in MCP template by [templateId].
     * If a server with the same template ID is already installed, returns the EXISTING entry
     * untouched so user customizations (command/args/url/env/enabled) are never overwritten.
     */
    fun installMcpTemplate(templateId: String, enabled: Boolean = true): McpServerEntry? {
        val tpl = MCP_TEMPLATES.firstOrNull { it.id.equals(templateId.trim(), ignoreCase = true) } ?: return null
        return synchronized(lock) {
            if (loadFailed) {
                _lastPersistError.value = STORAGE_FAILED_WRITE_ERROR
                return@synchronized null
            }
            val tplKey = normalizeMcpCollisionKey(tpl.id)
            val existing = _state.value.mcpServers.firstOrNull {
                it.id == tpl.id || normalizeMcpCollisionKey(it.id) == tplKey
            }
            if (existing != null) return@synchronized existing
            upsertMcpServerLocked(tpl.copy(enabled = enabled))
        }
    }

    /** Explicitly resets an installed (or installs a missing) MCP template back to its built-in defaults. */
    fun resetMcpTemplateToDefaults(templateId: String, enabled: Boolean = true): McpServerEntry? {
        val tpl = MCP_TEMPLATES.firstOrNull { it.id.equals(templateId.trim(), ignoreCase = true) } ?: return null
        return upsertMcpServer(tpl.copy(enabled = enabled))
    }

    fun toggleMcpServer(id: String, enabled: Boolean? = null): McpServerEntry? {
        val targetId = id.trim()
        if (targetId.isEmpty()) return null
        return synchronized(lock) {
            if (loadFailed) {
                _lastPersistError.value = STORAGE_FAILED_WRITE_ERROR
                return@synchronized null
            }
            val cur = _state.value
            var updated: McpServerEntry? = null
            val nextList = cur.mcpServers.map { s ->
                if (s.id != targetId) {
                    s
                } else {
                    val toggled = s.copy(enabled = enabled ?: !s.enabled)
                    updated = toggled
                    toggled
                }
            }
            val result = updated ?: return@synchronized null
            val candidate = cur.copy(mcpServers = nextList)
            if (!persistLocked(candidate)) return@synchronized null
            _state.value = candidate
            result
        }
    }

    fun deleteMcpServer(id: String): Boolean {
        val targetId = id.trim()
        if (targetId.isEmpty()) return false
        return synchronized(lock) {
            if (loadFailed) {
                _lastPersistError.value = STORAGE_FAILED_WRITE_ERROR
                return@synchronized false
            }
            val cur = _state.value
            val filtered = cur.mcpServers.filterNot { it.id == targetId }
            if (filtered.size == cur.mcpServers.size) return@synchronized false
            val candidate = cur.copy(mcpServers = filtered)
            if (!persistLocked(candidate)) return@synchronized false
            _state.value = candidate
            true
        }
    }

    /**
     * Safely syncs enabled CC-Switch MCP servers into `<codexHome>/config.toml` under managed
     * marker comments without corrupting `[desktop]`, built-in `[mcp_servers.sol_bridge]`,
     * or any user-authored manual MCP tables. Serialized via [SolTomlFileLock] and written
     * atomically via sibling temp-file rename. Refuses to touch `config.toml` when storage
     * is in [loadFailed] state.
     */
    fun syncEnabledMcpToCodexToml(codexHome: File): Boolean {
        synchronized(lock) {
            if (loadFailed) {
                _lastPersistError.value = STORAGE_UNAVAILABLE_SYNC_ERROR
                return false
            }
        }
        return runCatching {
            if (!codexHome.exists() && !codexHome.mkdirs() && !codexHome.isDirectory) return@runCatching false
            val configFile = File(codexHome, "config.toml")
            SolTomlFileLock.withLock(configFile) {
                val enabledServers = synchronized(lock) {
                    if (loadFailed) {
                        _lastPersistError.value = STORAGE_UNAVAILABLE_SYNC_ERROR
                        return@withLock false
                    }
                    _state.value.mcpServers.filter { it.enabled }
                }
                syncEnabledMcpToCodexTomlLocked(configFile, enabledServers)
            }
        }.getOrDefault(false)
    }

    // ── 2. Prompts / System Presets CRUD + Single-Active Toggle ──────────────────────────────

    fun listPrompts(): List<PromptPresetEntry> = _state.value.prompts

    fun upsertPrompt(entry: PromptPresetEntry): PromptPresetEntry? = synchronized(lock) {
        if (loadFailed) {
            _lastPersistError.value = STORAGE_FAILED_WRITE_ERROR
            return@synchronized null
        }
        val cur = _state.value
        val rawId = entry.id.trim()
        val finalId = rawId.ifEmpty { "prompt_" + UUID.randomUUID().toString().replace("-", "").take(8) }
        val existing = cur.prompts.firstOrNull { it.id == finalId }
        val clean = entry.copy(
            id = finalId,
            name = entry.name.trim().ifBlank { existing?.name ?: finalId },
            nameEn = entry.nameEn.trim().ifBlank { existing?.nameEn.orEmpty() },
            content = entry.content.trim(),
            description = entry.description.trim(),
            descriptionEn = entry.descriptionEn.trim(),
            builtIn = existing?.builtIn ?: entry.builtIn,
        )
        val replaced = if (existing != null) {
            cur.prompts.map { if (it.id == finalId) clean else it }
        } else {
            cur.prompts + clean
        }
        val nextActiveId = when {
            clean.enabled -> finalId
            cur.activePromptId == finalId -> ""
            else -> cur.activePromptId
        }
        val normalized = replaced.map { p -> p.copy(enabled = p.id == nextActiveId && nextActiveId.isNotEmpty()) }
        val candidate = cur.copy(prompts = normalized, activePromptId = nextActiveId)
        if (!persistLocked(candidate)) return@synchronized null
        _state.value = candidate
        normalized.first { it.id == finalId }
    }

    fun deletePrompt(id: String): Boolean {
        val targetId = id.trim()
        if (targetId.isEmpty()) return false
        return synchronized(lock) {
            if (loadFailed) {
                _lastPersistError.value = STORAGE_FAILED_WRITE_ERROR
                return@synchronized false
            }
            val cur = _state.value
            val existing = cur.prompts.firstOrNull { it.id == targetId } ?: return@synchronized false
            if (existing.builtIn) return@synchronized false
            val remaining = cur.prompts.filterNot { it.id == targetId }
            val nextActive = if (cur.activePromptId == targetId) "" else cur.activePromptId
            val candidate = cur.copy(
                prompts = remaining.map { it.copy(enabled = it.id == nextActive && nextActive.isNotEmpty()) },
                activePromptId = nextActive,
            )
            if (!persistLocked(candidate)) return@synchronized false
            _state.value = candidate
            true
        }
    }

    /**
     * Activates a single prompt preset by [id], or clears all active prompts when [id] is null/blank.
     * Returns `Pair(ok, activeEntry)` so callers can distinguish "deactivated successfully" (`true to null`)
     * from "persistence failed / blocked / unknown id" (`false to null`).
     */
    fun setActivePromptChecked(id: String?): Pair<Boolean, PromptPresetEntry?> {
        val targetId = id?.trim().orEmpty()
        return synchronized(lock) {
            if (loadFailed) {
                _lastPersistError.value = STORAGE_FAILED_WRITE_ERROR
                return@synchronized false to null
            }
            val cur = _state.value
            if (targetId.isEmpty()) {
                val candidate = cur.copy(
                    prompts = cur.prompts.map { if (it.enabled) it.copy(enabled = false) else it },
                    activePromptId = "",
                )
                if (!persistLocked(candidate)) return@synchronized false to null
                _state.value = candidate
                true to null
            } else {
                if (cur.prompts.none { it.id == targetId }) return@synchronized false to null
                val updated = cur.prompts.map { p -> p.copy(enabled = p.id == targetId) }
                val candidate = cur.copy(prompts = updated, activePromptId = targetId)
                if (!persistLocked(candidate)) return@synchronized false to null
                _state.value = candidate
                true to updated.first { it.id == targetId }
            }
        }
    }

    /** Activates a single prompt preset by [id], or clears all active prompts when [id] is null/blank. */
    fun activatePrompt(id: String?): PromptPresetEntry? = setActivePromptChecked(id).second

    fun activePrompt(): PromptPresetEntry? {
        val cur = _state.value
        val byId = cur.activePromptId.takeIf { it.isNotBlank() }?.let { id ->
            cur.prompts.firstOrNull { it.id == id }
        }
        return byId ?: cur.prompts.firstOrNull { it.enabled }
    }

    fun activePromptContent(): String? =
        activePrompt()?.content?.trim()?.takeIf { it.isNotEmpty() }

    /**
     * Prepends the active CC-Switch system prompt preset (when enabled and non-empty) ahead of
     * [baseSystemPrompt], returning [baseSystemPrompt] unchanged when no prompt preset is active
     * or when [baseSystemPrompt] already contains the active prompt.
     */
    fun applyActivePrompt(baseSystemPrompt: String): String {
        val active = activePromptContent()?.trim().orEmpty()
        if (active.isEmpty()) return baseSystemPrompt
        val base = baseSystemPrompt.trim()
        if (base.isEmpty()) return active
        if (base.contains(active)) return base
        return "$active\n\n$base"
    }

    /** Alias for [applyActivePrompt] so chat/agent runtimes apply active presets consistently. */
    fun prependActivePrompt(baseSystemPrompt: String): String = applyActivePrompt(baseSystemPrompt)

    // ── 3. Local Skills Inspector & Quick Creator ────────────────────────────────────────────

    fun scanLocalSkills(roots: List<File>): List<LocalSkillEntry> =
        Companion.scanLocalSkills(roots)

    fun createLocalSkill(
        skillsDir: File,
        slug: String,
        name: String,
        description: String,
        body: String,
    ): Result<File> = Companion.createLocalSkill(skillsDir, slug, name, description, body)

    fun deleteLocalSkill(skillDir: File, allowedRoots: List<File>): Boolean =
        Companion.deleteLocalSkill(skillDir, allowedRoots)

    // ── 4. Full Backup / Restore JSON (Secret-Redacted Export) ───────────────────────────────

    /**
     * Exports MCP servers and prompt presets as JSON with all non-allowlisted `env` AND `headers`
     * values redacted by default (`REDACTED_ENV_VALUE = "<REDACTED>"`).
     */
    fun exportExtrasJson(): String {
        val cur = _state.value
        val redactedMcp = cur.mcpServers.map { server ->
            server.copy(
                env = server.env.mapValues { (k, v) ->
                    if (shouldRedactValue(k, v)) REDACTED_ENV_VALUE else v
                },
                headers = server.headers.mapValues { (k, v) ->
                    if (shouldRedactValue(k, v)) REDACTED_ENV_VALUE else v
                },
            )
        }
        val payload = ExtrasBackupPayload(
            version = 1,
            mcpServers = redactedMcp,
            prompts = cur.prompts,
            activePromptId = cur.activePromptId,
        )
        return json.encodeToString(payload)
    }

    /**
     * Restores MCP servers and prompt presets from a backup JSON payload with structured counts.
     * Validates the entire payload atomically (rejecting duplicate normalized MCP IDs within the
     * same batch) and preserves existing local secrets ONLY when matching existing entry ID + key
     * AND incoming value is [REDACTED_ENV_VALUE].
     */
    fun importExtrasJsonDetailed(raw: String): ExtrasImportResult {
        if (loadFailed) {
            _lastPersistError.value = STORAGE_FAILED_WRITE_ERROR
            return ExtrasImportResult(
                ok = false,
                importedMcpCount = 0,
                importedPromptCount = 0,
                skippedCount = 0,
                failedCount = 0,
                message = "存储加载失败：请先重试加载或重置损坏存储后再导入",
            )
        }
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) {
            return ExtrasImportResult(false, 0, 0, 0, 0, "导入格式错误：JSON 内容为空")
        }
        val parsedObj = runCatching { json.parseToJsonElement(trimmed) }.getOrNull()
        if (parsedObj !is JsonObject) {
            return ExtrasImportResult(false, 0, 0, 0, 0, "导入格式错误：顶层必须为 JSON 对象")
        }
        if (!parsedObj.containsKey("mcpServers") && !parsedObj.containsKey("prompts")) {
            return ExtrasImportResult(false, 0, 0, 0, 0, "导入格式错误：必须包含 mcpServers 或 prompts 字段")
        }
        val payload = runCatching { json.decodeFromString<ExtrasBackupPayload>(trimmed) }.getOrElse { e ->
            return ExtrasImportResult(false, 0, 0, 0, 0, "导入格式错误：${e.message}")
        }
        if (payload.mcpServers.isEmpty() && payload.prompts.isEmpty()) {
            return ExtrasImportResult(false, 0, 0, 0, 0, "导入内容为空：未包含 MCP 服务或系统提示词")
        }

        return synchronized(lock) {
            if (loadFailed) {
                _lastPersistError.value = STORAGE_FAILED_WRITE_ERROR
                return@synchronized ExtrasImportResult(
                    ok = false,
                    importedMcpCount = 0,
                    importedPromptCount = 0,
                    skippedCount = 0,
                    failedCount = 0,
                    message = "存储加载失败：请先重试加载或重置损坏存储后再导入",
                    abortedCount = 0,
                )
            }
            val cur = _state.value
            val seenBatchMcpKeys = HashSet<String>()
            val seenBatchPromptIds = HashSet<String>()
            var skippedCount = 0
            var failedCount = 0
            var firstFailureReason = ""
            val validatedMcp = mutableListOf<McpServerEntry>()
            val validatedPrompts = mutableListOf<PromptPresetEntry>()
            var requestedEnabledPromptId = ""

            payload.mcpServers.forEach { rawEntry ->
                if (rawEntry.id.isBlank() && rawEntry.name.isBlank()) {
                    failedCount++
                    if (firstFailureReason.isEmpty()) firstFailureReason = "MCP 缺少有效标识或名称"
                    return@forEach
                }
                val normTransport = normalizeTransport(rawEntry.transport)
                val cleanCommand = rawEntry.command.trim()
                val cleanUrl = rawEntry.url.trim()
                if (normTransport == TRANSPORT_STDIO && cleanCommand.isEmpty()) {
                    failedCount++
                    if (firstFailureReason.isEmpty()) firstFailureReason = "STDIO MCP 缺少启动命令：${rawEntry.id.ifBlank { rawEntry.name }}"
                    return@forEach
                }
                if ((normTransport == TRANSPORT_HTTP || normTransport == TRANSPORT_SSE) && cleanUrl.isEmpty()) {
                    failedCount++
                    if (firstFailureReason.isEmpty()) firstFailureReason = "远程 MCP 缺少服务地址：${rawEntry.id.ifBlank { rawEntry.name }}"
                    return@forEach
                }
                val cleanId = sanitizeMcpEntryId(rawEntry.id.ifBlank { rawEntry.name })
                val safeId = if (cleanId == RESERVED_SOL_BRIDGE_ID) "ccswitch_$RESERVED_SOL_BRIDGE_ID" else cleanId
                val collisionKey = normalizeMcpCollisionKey(safeId)
                if (!seenBatchMcpKeys.add(collisionKey)) {
                    failedCount++
                    if (firstFailureReason.isEmpty()) firstFailureReason = "MCP 标识重复：$safeId"
                    return@forEach
                }
                val existing = cur.mcpServers.firstOrNull { it.id == safeId }
                    ?: cur.mcpServers.firstOrNull { normalizeMcpCollisionKey(it.id) == collisionKey }
                val resolvedEnv = LinkedHashMap<String, String>()
                rawEntry.env.forEach { (k, v) ->
                    val key = k.trim()
                    if (key.isEmpty()) return@forEach
                    val cleanVal = if (v == REDACTED_ENV_VALUE) {
                        existing?.env?.get(key).orEmpty()
                    } else {
                        v
                    }
                    resolvedEnv[key] = cleanVal
                }
                val resolvedHeaders = LinkedHashMap<String, String>()
                rawEntry.headers.forEach { (k, v) ->
                    val key = k.trim()
                    if (key.isEmpty()) return@forEach
                    val cleanVal = if (v == REDACTED_ENV_VALUE) {
                        existing?.headers?.get(key).orEmpty()
                    } else {
                        v
                    }
                    resolvedHeaders[key] = cleanVal
                }
                validatedMcp += rawEntry.copy(
                    id = safeId,
                    name = rawEntry.name.trim().ifBlank { safeId },
                    transport = normTransport,
                    command = cleanCommand,
                    args = rawEntry.args.toList(),
                    url = cleanUrl,
                    env = resolvedEnv,
                    headers = resolvedHeaders,
                    description = rawEntry.description.trim(),
                    descriptionEn = rawEntry.descriptionEn.trim(),
                )
            }

            val existingPromptsById = cur.prompts.associateBy { it.id }
            payload.prompts.forEach { rawPrompt ->
                val rawPid = rawPrompt.id.trim()
                val pid = rawPid.ifEmpty {
                    "prompt_" + UUID.randomUUID().toString().replace("-", "").take(8)
                }
                if (rawPid.isNotEmpty() && !seenBatchPromptIds.add(pid)) {
                    failedCount++
                    if (firstFailureReason.isEmpty()) firstFailureReason = "系统提示词标识重复：$pid"
                    return@forEach
                }
                val cleanContent = rawPrompt.content.trim()
                if (cleanContent.isEmpty()) {
                    failedCount++
                    if (firstFailureReason.isEmpty()) firstFailureReason = "系统提示词内容为空：$pid"
                    return@forEach
                }
                val existing = existingPromptsById[pid]
                val cleanPrompt = rawPrompt.copy(
                    id = pid,
                    name = rawPrompt.name.trim().ifBlank { existing?.name ?: pid },
                    nameEn = rawPrompt.nameEn.trim().ifBlank { existing?.nameEn.orEmpty() },
                    content = cleanContent,
                    description = rawPrompt.description.trim(),
                    descriptionEn = rawPrompt.descriptionEn.trim(),
                    builtIn = existing?.builtIn ?: rawPrompt.builtIn,
                )
                if (cleanPrompt.enabled && requestedEnabledPromptId.isEmpty()) {
                    requestedEnabledPromptId = pid
                }
                val unchangedBuiltIn = existing != null &&
                    existing.builtIn &&
                    cleanPrompt.name == existing.name &&
                    cleanPrompt.nameEn == existing.nameEn &&
                    cleanPrompt.content == existing.content &&
                    cleanPrompt.description == existing.description &&
                    cleanPrompt.descriptionEn == existing.descriptionEn &&
                    cleanPrompt.enabled == existing.enabled
                if (unchangedBuiltIn) {
                    skippedCount++
                    return@forEach
                }
                validatedPrompts += cleanPrompt
            }

            val validTotal = validatedMcp.size + validatedPrompts.size
            if (failedCount > 0) {
                return@synchronized ExtrasImportResult(
                    ok = false,
                    importedMcpCount = 0,
                    importedPromptCount = 0,
                    skippedCount = skippedCount,
                    failedCount = failedCount,
                    message = "导入校验失败：共 $failedCount 项重复或无效配置（$firstFailureReason），已中止 $validTotal 项有效配置，未写入任何变更",
                    abortedCount = validTotal,
                )
            }

            // Preserve all untouched pre-existing entries (including legacy entries sharing a normalized key).
            val mergedMcp = cur.mcpServers.toMutableList()
            validatedMcp.forEach { incoming ->
                val incomingKey = normalizeMcpCollisionKey(incoming.id)
                val matchIdx = mergedMcp.indexOfFirst { it.id == incoming.id }
                    .takeIf { it >= 0 }
                    ?: mergedMcp.indexOfFirst { normalizeMcpCollisionKey(it.id) == incomingKey }
                if (matchIdx >= 0) {
                    mergedMcp[matchIdx] = incoming
                } else {
                    mergedMcp += incoming
                }
            }

            val mergedPrompts = LinkedHashMap<String, PromptPresetEntry>()
            cur.prompts.forEach { mergedPrompts[it.id] = it }
            validatedPrompts.forEach { mergedPrompts[it.id] = it }

            val activeExplicitlyDisabled = cur.activePromptId.isNotEmpty() &&
                validatedPrompts.any { it.id == cur.activePromptId && !it.enabled }
            val candidateActive = payload.activePromptId.trim().takeIf { it.isNotEmpty() && it in mergedPrompts }
                ?: requestedEnabledPromptId.takeIf { it.isNotEmpty() && it in mergedPrompts }
                ?: cur.activePromptId.takeIf { !activeExplicitlyDisabled && it in mergedPrompts }
                ?: ""

            if (validatedMcp.isEmpty() && validatedPrompts.isEmpty() && candidateActive == cur.activePromptId && skippedCount > 0) {
                return@synchronized ExtrasImportResult(
                    ok = true,
                    importedMcpCount = 0,
                    importedPromptCount = 0,
                    skippedCount = skippedCount,
                    failedCount = 0,
                    message = "✓ 未发现新变更（已跳过 $skippedCount 项未修改的内置提示词）",
                    abortedCount = 0,
                )
            }

            val finalPrompts = ensureBuiltInPrompts(mergedPrompts.values.toList())
                .map { it.copy(enabled = it.id == candidateActive && candidateActive.isNotEmpty()) }

            val candidate = ExtrasState(
                mcpServers = mergedMcp.toList(),
                prompts = finalPrompts,
                activePromptId = candidateActive,
            )
            if (!persistLocked(candidate)) {
                return@synchronized ExtrasImportResult(
                    ok = false,
                    importedMcpCount = 0,
                    importedPromptCount = 0,
                    skippedCount = skippedCount,
                    failedCount = 0,
                    message = "导入保存失败：${_lastPersistError.value ?: "磁盘写入失败"}",
                    abortedCount = validTotal,
                )
            }
            _state.value = candidate
            val skipSuffix = if (skippedCount > 0) "（已跳过 $skippedCount 项未修改的内置提示词）" else ""
            ExtrasImportResult(
                ok = true,
                importedMcpCount = validatedMcp.size,
                importedPromptCount = validatedPrompts.size,
                skippedCount = skippedCount,
                failedCount = 0,
                message = "✓ 已导入 ${validatedMcp.size} 个 MCP 服务、${validatedPrompts.size} 个系统提示词$skipSuffix",
                abortedCount = 0,
            )
        }
    }

    /**
     * Restores MCP servers and prompt presets from a backup JSON payload.
     * Delegates to [importExtrasJsonDetailed].
     */
    fun importExtrasJson(raw: String): Pair<Boolean, String> {
        val result = importExtrasJsonDetailed(raw)
        return result.ok to result.message
    }

    // ── Internal Persistence Helpers ─────────────────────────────────────────────────────────

    private fun persistLocked(candidate: ExtrasState): Boolean {
        if (loadFailed) {
            _lastPersistError.value = STORAGE_FAILED_WRITE_ERROR
            logWarn("Skipping extras disk write because encrypted store failed to load (fail-closed)")
            return false
        }
        return runCatching {
            val encoded = json.encodeToString(candidate)
            val enc = cipher.encryptStringToBase64(encoded)
            if (enc.isBlank()) {
                throw IllegalStateException("Blank KeyStore ciphertext")
            }
            val wire = "$ENC_PREFIX$enc"
            SolLocalCipher.writeBytesAtomically(storeFile, wire.toByteArray(Charsets.UTF_8))
            _lastPersistError.value = null
            true
        }.getOrElse { err ->
            val msg = err.message?.ifBlank { err.javaClass.simpleName } ?: "Extras persistence failed"
            _lastPersistError.value = msg
            logWarn("Extras persistence failed: $msg")
            false
        }
    }

    private fun loadInitial(): ExtrasState {
        loadGen++
        _storageLoadGeneration.value = loadGen
        val loaded = if (!storeFile.exists()) {
            loadFailed = false
            null
        } else {
            runCatching {
                val raw = storeFile.readText(Charsets.UTF_8).trim()
                if (raw.isEmpty()) {
                    loadFailed = false
                    return@runCatching null
                }
                val plain = when {
                    raw.startsWith(ENC_PREFIX) -> {
                        val dec = cipher.decryptStringFromBase64(raw.removePrefix(ENC_PREFIX))
                        if (dec.isBlank()) throw IllegalStateException("Decrypted extras payload was blank")
                        dec
                    }
                    raw.startsWith("{") -> raw
                    else -> throw IllegalStateException("Unrecognized extras store header")
                }
                val parsed = json.decodeFromString<ExtrasState>(plain)
                loadFailed = false
                parsed
            }.getOrElse { err ->
                loadFailed = true
                logWarn("Extras store load failed (fail-closed): ${err.message}")
                null
            }
        }
        val base = loaded ?: ExtrasState()
        val withDefaults = ensureBuiltInPrompts(base.prompts)
        val activeId = base.activePromptId.trim().takeIf { id -> id.isNotEmpty() && withDefaults.any { it.id == id } }
            ?: withDefaults.firstOrNull { it.enabled }?.id.orEmpty()
        val syncedPrompts = withDefaults.map { it.copy(enabled = it.id == activeId && activeId.isNotEmpty()) }
        return base.copy(prompts = syncedPrompts, activePromptId = activeId)
    }

    private fun ensureBuiltInPrompts(current: List<PromptPresetEntry>): List<PromptPresetEntry> {
        val existingIds = current.map { it.id }.toSet()
        val missing = PROMPT_DEFAULTS.filter { it.id !in existingIds }
        return if (missing.isEmpty()) current else missing + current
    }

    private fun logWarn(msg: String) {
        runCatching { Log.w("SolCcSwitchExtrasStore", msg) }
    }

    companion object {
        const val TRANSPORT_STDIO = "stdio"
        const val TRANSPORT_HTTP = "http"
        const val TRANSPORT_SSE = "sse"
        const val REDACTED_ENV_VALUE = "<REDACTED>"

        private const val STORE_FILE_NAME = "ccswitch_extras_v1.json"
        private const val ENC_PREFIX = "ENC1:"
        private const val RESERVED_SOL_BRIDGE_ID = "sol_bridge"
        private const val STORAGE_FAILED_WRITE_ERROR =
            "Encrypted extras storage failed to load; retry load or reset corrupted storage before modifying"
        private const val STORAGE_UNAVAILABLE_SYNC_ERROR =
            "Storage unavailable; recover or reset before syncing"
        private const val BACKUP_BEFORE_RESET_FAILED_ERROR =
            "Failed to back up corrupted storage before reset"
        private const val MANAGED_MCP_START_MARKER = "# >>> ccswitch-managed-mcp-start >>>"
        private const val MANAGED_MCP_END_MARKER = "# <<< ccswitch-managed-mcp-end <<<"
        private const val MAX_SCAN_ROOTS = 16
        private const val MAX_SCAN_SKILLS = 200
        private const val MAX_SKILL_FILE_BYTES = 65_536
        private const val MAX_MCP_ENTRY_ID_LENGTH = 48
        private const val MAX_UNIQUE_ID_SEQUENTIAL_ATTEMPTS = 10_000
        private const val MAX_UNIQUE_ID_RANDOM_ATTEMPTS = 32

        private val SAFE_UNREDACTED_KEYS = setOf(
            "CONTENT-TYPE",
            "ACCEPT",
            "USER-AGENT",
            "NODE_ENV",
            "LANG",
            "TZ",
            "LOG_LEVEL",
        )
        private val SKILL_SLUG_REGEX = Regex("^[a-z0-9][a-z0-9-]{0,46}[a-z0-9]$")
        private val TOML_BARE_KEY_REGEX = Regex("^[A-Za-z0-9_-]+$")

        val MCP_TEMPLATES: List<McpServerEntry> = listOf(
            McpServerEntry(
                id = "filesystem",
                name = "Filesystem",
                transport = TRANSPORT_STDIO,
                command = "npx",
                args = listOf("-y", "@modelcontextprotocol/server-filesystem", "."),
                enabled = false,
                description = "安全读写本地指定目录的文件与文件夹",
                descriptionEn = "Read and write files inside allowed local directories",
            ),
            McpServerEntry(
                id = "fetch",
                name = "Fetch",
                transport = TRANSPORT_STDIO,
                command = "uvx",
                args = listOf("mcp-server-fetch"),
                enabled = false,
                description = "抓取网页并自动转换为干净 Markdown 供模型阅读",
                descriptionEn = "Fetch web pages and convert HTML into clean Markdown",
            ),
            McpServerEntry(
                id = "github",
                name = "GitHub",
                transport = TRANSPORT_STDIO,
                command = "npx",
                args = listOf("-y", "@modelcontextprotocol/server-github"),
                env = mapOf("GITHUB_PERSONAL_ACCESS_TOKEN" to ""),
                enabled = false,
                description = "管理 GitHub 仓库、Issue、PR 与代码搜索",
                descriptionEn = "Manage GitHub repositories, issues, PRs, and code search",
            ),
            McpServerEntry(
                id = "memory",
                name = "Memory",
                transport = TRANSPORT_STDIO,
                command = "npx",
                args = listOf("-y", "@modelcontextprotocol/server-memory"),
                enabled = false,
                description = "基于知识图谱的跨会话持久记忆存储",
                descriptionEn = "Persistent knowledge-graph memory across sessions",
            ),
            McpServerEntry(
                id = "sequential-thinking",
                name = "Sequential Thinking",
                transport = TRANSPORT_STDIO,
                command = "npx",
                args = listOf("-y", "@modelcontextprotocol/server-sequential-thinking"),
                enabled = false,
                description = "结构化分步推理与复杂问题反思规划",
                descriptionEn = "Structured step-by-step reasoning and problem decomposition",
            ),
            McpServerEntry(
                id = "context7",
                name = "Context7",
                transport = TRANSPORT_STDIO,
                command = "npx",
                args = listOf("-y", "@upstash/context7-mcp@latest"),
                enabled = false,
                description = "实时查询主流开源库与框架的最新官方文档",
                descriptionEn = "Look up up-to-date documentation for libraries and frameworks",
            ),
            McpServerEntry(
                id = "playwright",
                name = "Playwright",
                transport = TRANSPORT_STDIO,
                command = "npx",
                args = listOf("-y", "@playwright/mcp@latest"),
                enabled = false,
                description = "自动化浏览器交互、页面快照与端到端测试",
                descriptionEn = "Automated browser control, snapshots, and end-to-end testing",
            ),
        )

        val PROMPT_DEFAULTS: List<PromptPresetEntry> = listOf(
            PromptPresetEntry(
                id = "prompt_fullstack_architect",
                name = "全栈架构师",
                nameEn = "Full-Stack Architect",
                content = "You are a pragmatic Full-Stack Architect. Favor clear boundaries, minimal complexity, strong invariants, explicit error handling, and verifiable tests. State key trade-offs concisely before proposing structural changes.",
                description = "系统架构、API 设计与高质量工程落地",
                descriptionEn = "System architecture, clean API design, and production engineering",
                enabled = false,
                builtIn = true,
            ),
            PromptPresetEntry(
                id = "prompt_strict_reviewer",
                name = "严格代码审查",
                nameEn = "Strict Code Reviewer",
                content = "Act as a strict senior code reviewer. Prioritize correctness, security vulnerabilities, race conditions, resource leaks, and regression risks over style nitpicks. Cite exact failure scenarios and propose minimal surgical fixes.",
                description = "聚焦安全漏洞、并发竞态与回归风险审查",
                descriptionEn = "Focus on security bugs, concurrency hazards, and regressions",
                enabled = false,
                builtIn = true,
            ),
            PromptPresetEntry(
                id = "prompt_concise_mobile",
                name = "精简移动助手",
                nameEn = "Concise Mobile Assistant",
                content = "Give concise, conclusion-first answers optimized for mobile reading. Use short paragraphs and crisp bullet points; avoid filler, repetition, and unnecessary preambles.",
                description = "结论先行、短句直达的移动端阅读风格",
                descriptionEn = "Conclusion-first, scannable answers tailored for mobile screens",
                enabled = false,
                builtIn = true,
            ),
            PromptPresetEntry(
                id = "prompt_bilingual_translator",
                name = "双语技术翻译",
                nameEn = "Bilingual Technical Translator",
                content = "Translate between Chinese and English with technical accuracy and natural phrasing. Preserve code blocks, CLI flags, API identifiers, URLs, and Markdown structure verbatim.",
                description = "保留代码与术语的中英专业技术互译",
                descriptionEn = "Accurate Chinese-English technical translation preserving code and terms",
                enabled = false,
                builtIn = true,
            ),
        )

        fun isSafeUnredactedKey(key: String): Boolean =
            key.trim().uppercase(Locale.ROOT) in SAFE_UNREDACTED_KEYS

        fun shouldRedactValue(key: String, value: String): Boolean =
            value.isNotBlank() && !isSafeUnredactedKey(key)

        fun isSensitiveEnvKey(key: String): Boolean = !isSafeUnredactedKey(key)

        fun normalizeTransport(raw: String): String = when (raw.trim().lowercase(Locale.ROOT)) {
            TRANSPORT_HTTP, "streamable-http", "streamable_http" -> TRANSPORT_HTTP
            TRANSPORT_SSE -> TRANSPORT_SSE
            else -> TRANSPORT_STDIO
        }

        fun sanitizeMcpEntryId(raw: String): String {
            val cleaned = raw.trim().lowercase(Locale.ROOT)
                .replace(Regex("[^a-z0-9_-]+"), "_")
                .replace(Regex("_+"), "_")
                .trim('_', '-')
            return cleaned.take(MAX_MCP_ENTRY_ID_LENGTH).trim('_', '-').ifBlank { "mcp_server" }
        }

        /** Sanitizes a server ID into a valid TOML table key under `[mcp_servers.<safe_id>]` (never `sol_bridge`). */
        fun sanitizeTomlMcpId(rawId: String): String {
            val base = sanitizeMcpEntryId(rawId)
            return if (base == RESERVED_SOL_BRIDGE_ID) "ccswitch_$RESERVED_SOL_BRIDGE_ID" else base
        }

        /**
         * Canonical collision key for comparing legacy and newly sanitized MCP IDs
         * (e.g. `"My-Server!"`, `"my-server"`, `"my_server"`, and `"My Server"` all map to `"my_server"`).
         */
        internal fun normalizeMcpCollisionKey(rawId: String): String {
            val base = sanitizeTomlMcpId(rawId)
            return base.replace('-', '_').replace(Regex("_+"), "_").trim('_').ifBlank { "mcp_server" }
        }

        internal fun escapeTomlString(raw: String): String = buildString(raw.length + 8) {
            for (ch in raw) {
                when (ch) {
                    '\\' -> append("\\\\")
                    '"' -> append("\\\"")
                    '\b' -> append("\\b")
                    '\t' -> append("\\t")
                    '\n' -> append("\\n")
                    '\u000C' -> append("\\f")
                    '\r' -> append("\\r")
                    else -> {
                        val code = ch.code
                        if (code < 0x20 || code == 0x7F) {
                            append("\\u")
                            append(code.toString(16).padStart(4, '0'))
                        } else {
                            append(ch)
                        }
                    }
                }
            }
        }

        internal fun formatTomlKey(key: String): String =
            if (TOML_BARE_KEY_REGEX.matches(key)) key else "\"${escapeTomlString(key)}\""

        /**
         * Pure TOML merger that updates ONLY the CC-Switch managed MCP block while preserving
         * `[desktop]`, built-in `[mcp_servers.sol_bridge]`, manual `[mcp_servers.*]` tables,
         * multiline strings, line endings (`\r\n` vs `\n`), and all other TOML tables verbatim.
         * Throws [IllegalStateException] if marker pairing is malformed, root `mcp_servers` is
         * a sealed inline table / non-table / array of tables while enabled servers need to be
         * written, or post-merge validation detects invalid/duplicate TOML definitions.
         */
        fun mergeMcpConfigToml(existingToml: String, enabledServers: List<McpServerEntry>): String {
            val (preserved, hadManagedBlock) = stripManagedMcpBlockWithFlag(existingToml)
            val eol = if ("\r\n" in existingToml) "\r\n" else "\n"
            val analysis = analyzeMcpToml(preserved)
            val unmanagedMcpIds = analysis.unmanagedMcpIds

            val usedIds = HashSet<String>(unmanagedMcpIds).apply { add(RESERVED_SOL_BRIDGE_ID) }
            val renderedTables = mutableListOf<String>()
            for (server in enabledServers) {
                if (!server.enabled) continue
                val transport = normalizeTransport(server.transport)
                val valid = when (transport) {
                    TRANSPORT_HTTP, TRANSPORT_SSE -> server.url.isNotBlank()
                    else -> server.command.isNotBlank()
                }
                if (!valid) continue

                val baseId = sanitizeTomlMcpId(server.id.ifBlank { server.name })
                val safeId = allocateUniqueTomlMcpId(baseId, usedIds)
                usedIds.add(safeId)
                renderedTables += renderMcpServerTomlBlock(safeId, server, transport, eol)
            }

            if (renderedTables.isNotEmpty()) {
                if (analysis.rootMcpServersSealedByInline) {
                    throw IllegalStateException("Cannot extend inline table 'mcp_servers'")
                }
                if (analysis.rootMcpServersNonTable) {
                    throw IllegalStateException("Cannot extend non-table 'mcp_servers'")
                }
                if (analysis.rootMcpServersIsArrayOfTables) {
                    throw IllegalStateException("Cannot extend array-of-tables 'mcp_servers'")
                }
            }

            val merged = if (renderedTables.isEmpty()) {
                if (!hadManagedBlock) {
                    preserved
                } else {
                    val trimmedPreserved = stripTrailingBlankLines(preserved)
                    if (trimmedPreserved.isEmpty()) "" else "$trimmedPreserved$eol"
                }
            } else {
                val managedBlock = buildString {
                    append(MANAGED_MCP_START_MARKER).append(eol)
                    renderedTables.forEachIndexed { idx, block ->
                        if (idx > 0) append(eol)
                        append(block)
                    }
                    append(MANAGED_MCP_END_MARKER)
                }
                val trimmedPreserved = stripTrailingBlankLines(preserved)
                if (trimmedPreserved.isEmpty()) {
                    "$managedBlock$eol"
                } else {
                    "$trimmedPreserved$eol$eol$managedBlock$eol"
                }
            }

            validateMergedMcpToml(merged)
            return merged
        }

        /** Atomically writes merged MCP entries into `<codexHome>/config.toml` under [SolTomlFileLock]. */
        fun syncEnabledMcpToCodexToml(codexHome: File, enabledServers: List<McpServerEntry>): Boolean =
            runCatching {
                if (!codexHome.exists() && !codexHome.mkdirs() && !codexHome.isDirectory) {
                    return@runCatching false
                }
                val configFile = File(codexHome, "config.toml")
                SolTomlFileLock.withLock(configFile) {
                    syncEnabledMcpToCodexTomlLocked(configFile, enabledServers)
                }
            }.getOrDefault(false)

        private fun syncEnabledMcpToCodexTomlLocked(
            configFile: File,
            enabledServers: List<McpServerEntry>,
        ): Boolean {
            val existing = if (configFile.isFile) configFile.readText(Charsets.UTF_8) else ""
            val merged = mergeMcpConfigToml(existing, enabledServers)
            if (configFile.isFile && merged == existing) return true
            SolLocalCipher.writeBytesAtomically(configFile, merged.toByteArray(Charsets.UTF_8))
            return true
        }

        private data class ManagedMarkerSpan(val start: Int, val end: Int)

        private data class TomlLexState(
            val multilineDelimiter: String?,
            val arrayDepth: Int,
            val inlineTableDepth: Int,
        )

        private fun findManagedMarkerSpans(raw: String): List<ManagedMarkerSpan> {
            if (raw.isEmpty()) return emptyList()
            val spans = mutableListOf<ManagedMarkerSpan>()
            var pos = if (raw.startsWith("\uFEFF")) 1 else 0
            var lex = TomlLexState(null, 0, 0)
            var insideManaged = false
            var managedStart = -1

            while (pos < raw.length) {
                val lineStart = pos
                var idx = pos
                while (idx < raw.length && raw[idx] != '\n' && raw[idx] != '\r') idx++
                val contentEnd = idx
                val lineEnd = when {
                    idx < raw.length && raw[idx] == '\r' && idx + 1 < raw.length && raw[idx + 1] == '\n' -> idx + 2
                    idx < raw.length && (raw[idx] == '\n' || raw[idx] == '\r') -> idx + 1
                    else -> idx
                }
                val lineContent = raw.substring(lineStart, contentEnd)
                val atTopLevel = lex.multilineDelimiter == null && lex.arrayDepth == 0 && lex.inlineTableDepth == 0

                if (atTopLevel) {
                    val trimmed = lineContent.trim()
                    if (trimmed == MANAGED_MCP_START_MARKER) {
                        if (insideManaged) {
                            throw IllegalStateException("Incomplete or malformed ccswitch managed MCP block")
                        }
                        insideManaged = true
                        managedStart = lineStart
                        pos = lineEnd
                        continue
                    }
                    if (trimmed == MANAGED_MCP_END_MARKER) {
                        if (!insideManaged) {
                            throw IllegalStateException("Incomplete or malformed ccswitch managed MCP block")
                        }
                        spans += ManagedMarkerSpan(managedStart, lineEnd)
                        insideManaged = false
                        managedStart = -1
                        pos = lineEnd
                        continue
                    }
                    val firstNonWs = skipTomlWhitespace(lineContent, 0)
                    if (firstNonWs >= lineContent.length || lineContent[firstNonWs] == '#' || lineContent[firstNonWs] == '[') {
                        pos = lineEnd
                        continue
                    }
                }

                lex = scanTomlLexicalLine(lineContent, lex)
                pos = lineEnd
            }

            if (insideManaged) {
                throw IllegalStateException("Incomplete or malformed ccswitch managed MCP block")
            }
            return spans
        }

        private fun validateManagedMarkerPairing(raw: String) {
            findManagedMarkerSpans(raw)
        }

        private fun stripManagedMcpBlockWithFlag(raw: String): Pair<String, Boolean> {
            if (raw.isEmpty()) return "" to false
            val spans = findManagedMarkerSpans(raw)
            if (spans.isEmpty()) return raw to false
            val sb = StringBuilder(raw.length)
            var cursor = 0
            for (span in spans) {
                sb.append(raw, cursor, span.start)
                cursor = span.end
            }
            sb.append(raw, cursor, raw.length)
            return sb.toString() to true
        }

        private fun stripManagedMcpBlock(raw: String): String =
            stripManagedMcpBlockWithFlag(raw).first

        private fun stripTrailingBlankLines(raw: String): String {
            var end = raw.length
            while (end > 0) {
                var lineEnd = end
                if (lineEnd > 0 && raw[lineEnd - 1] == '\n') {
                    lineEnd--
                    if (lineEnd > 0 && raw[lineEnd - 1] == '\r') lineEnd--
                } else if (lineEnd > 0 && raw[lineEnd - 1] == '\r') {
                    lineEnd--
                } else {
                    var wsStart = lineEnd
                    while (wsStart > 0 && (raw[wsStart - 1] == ' ' || raw[wsStart - 1] == '\t')) wsStart--
                    if (wsStart == 0) return ""
                    if (raw[wsStart - 1] == '\n' || raw[wsStart - 1] == '\r') {
                        end = wsStart
                        continue
                    }
                    return raw.substring(0, end)
                }
                var lineStart = lineEnd
                while (lineStart > 0 && raw[lineStart - 1] != '\n' && raw[lineStart - 1] != '\r') lineStart--
                var onlyWs = true
                for (k in lineStart until lineEnd) {
                    if (raw[k] != ' ' && raw[k] != '\t') {
                        onlyWs = false
                        break
                    }
                }
                if (onlyWs) {
                    end = lineStart
                } else {
                    return raw.substring(0, lineEnd)
                }
            }
            return ""
        }

        private fun scanTomlLexicalLine(line: String, state: TomlLexState): TomlLexState {
            var multiline = state.multilineDelimiter
            var arrayDepth = state.arrayDepth
            var inlineTableDepth = state.inlineTableDepth
            var i = 0
            val n = line.length
            while (i < n) {
                if (multiline != null) {
                    val qChar = multiline[0]
                    val allowEscapes = multiline == "\"\"\""
                    if (allowEscapes && line[i] == '\\') {
                        i += 2
                        continue
                    }
                    if (line[i] == qChar) {
                        var quotes = 0
                        while (i + quotes < n && line[i + quotes] == qChar) quotes++
                        if (quotes < 3) {
                            i += quotes
                        } else if (quotes <= 5) {
                            i += quotes
                            multiline = null
                        } else {
                            throw IllegalStateException("Too many consecutive quotes in TOML multiline string")
                        }
                        continue
                    }
                    i++
                    continue
                }
                val c = line[i]
                when {
                    c == '#' -> return TomlLexState(null, arrayDepth, inlineTableDepth)
                    line.startsWith("\"\"\"", i) -> {
                        multiline = "\"\"\""
                        i += 3
                    }
                    line.startsWith("'''", i) -> {
                        multiline = "'''"
                        i += 3
                    }
                    c == '"' -> {
                        i = parseTomlBasicString(line, i)?.second ?: return TomlLexState(null, arrayDepth, inlineTableDepth)
                    }
                    c == '\'' -> {
                        i = parseTomlLiteralString(line, i)?.second ?: return TomlLexState(null, arrayDepth, inlineTableDepth)
                    }
                    c == '[' -> {
                        arrayDepth++
                        i++
                    }
                    c == ']' -> {
                        if (arrayDepth > 0) arrayDepth--
                        i++
                    }
                    c == '{' -> {
                        inlineTableDepth++
                        i++
                    }
                    c == '}' -> {
                        if (inlineTableDepth > 0) inlineTableDepth--
                        i++
                    }
                    else -> i++
                }
            }
            return TomlLexState(multiline, arrayDepth, inlineTableDepth)
        }

        private data class TomlScopedSegment(val key: String, val arrayIndex: Int? = null)

        private data class TomlAnalysis(
            val unmanagedMcpIds: Set<String>,
            val rootMcpServersSealedByInline: Boolean,
            val rootMcpServersNonTable: Boolean,
            val rootMcpServersIsArrayOfTables: Boolean,
        )

        private fun analyzeMcpToml(toml: String): TomlAnalysis {
            if (toml.isEmpty()) {
                return TomlAnalysis(
                    unmanagedMcpIds = emptySet(),
                    rootMcpServersSealedByInline = false,
                    rootMcpServersNonTable = false,
                    rootMcpServersIsArrayOfTables = false,
                )
            }
            return TomlDocumentValidator(toml).analyze()
        }

        internal fun validateMergedMcpToml(toml: String) {
            if (toml.isEmpty()) return
            validateManagedMarkerPairing(toml)
            TomlDocumentValidator(toml).analyze()
        }

        /**
         * Conformant TOML 1.0 validator & MCP structure analyzer supporting:
         * - Multiline basic (`"""..."""`) and literal (`'''...'''`) strings with TOML escapes
         * - Bare, basic-quoted, and literal-quoted dotted keys & table headers
         * - Sealed inline table detection (rejecting `[mcp_servers.x]` / key extensions of inline tables)
         * - `[[array_of_tables]]` element ancestry via [TomlScopedSegment] + `arrayTableCounts`
         */
        private class TomlDocumentValidator(private val raw: String) {
            private val n = raw.length
            private var i = if (raw.startsWith("\uFEFF")) 1 else 0
            private val rootMcpServersScopedPath = listOf(TomlScopedSegment("mcp_servers"))

            private val explicitStandardTables = HashSet<List<TomlScopedSegment>>()
            private val implicitSuperTables = HashSet<List<TomlScopedSegment>>()
            private val dottedDefinedTables = HashSet<List<TomlScopedSegment>>()
            private val definedValues = HashSet<List<TomlScopedSegment>>()
            private val sealedInlineTables = HashSet<List<TomlScopedSegment>>()
            private val arrayTableCounts = HashMap<List<TomlScopedSegment>, Int>()
            private val unmanagedMcpIds = LinkedHashSet<String>()

            private fun isHorizWs(c: Char) = c == ' ' || c == '\t'
            private fun isBareKeyChar(c: Char) =
                c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c == '_' || c == '-'

            private fun skipHorizWs() {
                while (i < n && isHorizWs(raw[i])) i++
            }

            private fun skipCommentToEol() {
                if (i < n && raw[i] == '#') {
                    while (i < n && raw[i] != '\n' && raw[i] != '\r') i++
                }
            }

            private fun consumeNewline(): Boolean {
                if (i >= n) return false
                if (raw[i] == '\r' && i + 1 < n && raw[i + 1] == '\n') {
                    i += 2
                    return true
                }
                if (raw[i] == '\n') {
                    i += 1
                    return true
                }
                return false
            }

            private fun formatPath(path: List<String>): String = path.joinToString(".")
            private fun formatScopedPath(path: List<TomlScopedSegment>): String = path.joinToString(".") { it.key }

            private fun decodeEscape(sb: StringBuilder) {
                if (i >= n) throw IllegalStateException("Unterminated escape in TOML string")
                when (val ch = raw[i++]) {
                    'b' -> sb.append('\b')
                    't' -> sb.append('\t')
                    'n' -> sb.append('\n')
                    'f' -> sb.append('\u000C')
                    'r' -> sb.append('\r')
                    '"' -> sb.append('"')
                    '\\' -> sb.append('\\')
                    'u' -> {
                        if (i + 4 > n) throw IllegalStateException("Invalid \\u escape in TOML string")
                        val code = raw.substring(i, i + 4).toIntOrNull(16)
                            ?: throw IllegalStateException("Invalid \\u hex in TOML string")
                        i += 4
                        sb.append(code.toChar())
                    }
                    'U' -> {
                        if (i + 8 > n) throw IllegalStateException("Invalid \\U escape in TOML string")
                        val code = raw.substring(i, i + 8).toIntOrNull(16)
                            ?: throw IllegalStateException("Invalid \\U hex in TOML string")
                        i += 8
                        if (!Character.isValidCodePoint(code)) {
                            throw IllegalStateException("Invalid Unicode code point in TOML string")
                        }
                        sb.append(String(Character.toChars(code)))
                    }
                    else -> throw IllegalStateException("Unsupported escape \\$ch in TOML string")
                }
            }

            private fun parseBasicString(): String {
                i++ // opening "
                val sb = StringBuilder()
                while (i < n) {
                    val ch = raw[i++]
                    when {
                        ch == '"' -> return sb.toString()
                        ch == '\\' -> decodeEscape(sb)
                        ch == '\n' || ch == '\r' -> throw IllegalStateException("Newline in TOML basic string")
                        else -> sb.append(ch)
                    }
                }
                throw IllegalStateException("Unterminated TOML basic string")
            }

            private fun parseMultilineBasicString(): String {
                i += 3 // opening """
                consumeNewline()
                val sb = StringBuilder()
                while (i < n) {
                    val ch = raw[i]
                    if (ch == '"') {
                        var quotes = 0
                        while (i + quotes < n && raw[i + quotes] == '"') quotes++
                        if (quotes < 3) {
                            repeat(quotes) { sb.append('"') }
                            i += quotes
                        } else if (quotes <= 5) {
                            repeat(quotes - 3) { sb.append('"') }
                            i += quotes
                            return sb.toString()
                        } else {
                            throw IllegalStateException("Too many consecutive quotes in TOML multiline basic string")
                        }
                    } else if (ch == '\\') {
                        i++
                        val save = i
                        while (i < n && isHorizWs(raw[i])) i++
                        if (consumeNewline()) {
                            while (i < n && (isHorizWs(raw[i]) || raw[i] == '\n' || raw[i] == '\r')) i++
                        } else {
                            i = save
                            decodeEscape(sb)
                        }
                    } else {
                        sb.append(ch)
                        i++
                    }
                }
                throw IllegalStateException("Unterminated TOML multiline basic string")
            }

            private fun parseLiteralString(): String {
                i++ // opening '
                val start = i
                while (i < n) {
                    val ch = raw[i++]
                    if (ch == '\'') return raw.substring(start, i - 1)
                    if (ch == '\n' || ch == '\r') throw IllegalStateException("Newline in TOML literal string")
                }
                throw IllegalStateException("Unterminated TOML literal string")
            }

            private fun parseMultilineLiteralString(): String {
                i += 3 // opening '''
                consumeNewline()
                val sb = StringBuilder()
                while (i < n) {
                    val ch = raw[i]
                    if (ch == '\'') {
                        var quotes = 0
                        while (i + quotes < n && raw[i + quotes] == '\'') quotes++
                        if (quotes < 3) {
                            repeat(quotes) { sb.append('\'') }
                            i += quotes
                        } else if (quotes <= 5) {
                            repeat(quotes - 3) { sb.append('\'') }
                            i += quotes
                            return sb.toString()
                        } else {
                            throw IllegalStateException("Too many consecutive quotes in TOML multiline literal string")
                        }
                    } else {
                        sb.append(ch)
                        i++
                    }
                }
                throw IllegalStateException("Unterminated TOML multiline literal string")
            }

            private fun parseSimpleKey(): String {
                if (i >= n) throw IllegalStateException("Expected TOML key")
                return when (raw[i]) {
                    '"' -> {
                        if (i + 2 < n && raw[i + 1] == '"' && raw[i + 2] == '"') {
                            throw IllegalStateException("Multiline string not allowed as TOML key")
                        }
                        parseBasicString()
                    }
                    '\'' -> {
                        if (i + 2 < n && raw[i + 1] == '\'' && raw[i + 2] == '\'') {
                            throw IllegalStateException("Multiline literal string not allowed as TOML key")
                        }
                        parseLiteralString()
                    }
                    else -> {
                        val start = i
                        while (i < n && isBareKeyChar(raw[i])) i++
                        if (i == start) throw IllegalStateException("Invalid TOML bare key at $i")
                        raw.substring(start, i)
                    }
                }
            }

            private fun parseKeyPath(): List<String> {
                val parts = mutableListOf<String>()
                parts += parseSimpleKey()
                while (true) {
                    skipHorizWs()
                    if (i < n && raw[i] == '.') {
                        i++
                        skipHorizWs()
                        parts += parseSimpleKey()
                    } else {
                        break
                    }
                }
                return parts
            }

            private fun parseArray() {
                i++ // [
                while (true) {
                    while (i < n) {
                        if (isHorizWs(raw[i])) {
                            i++
                        } else if (consumeNewline()) {
                            // continue
                        } else if (raw[i] == '#') {
                            skipCommentToEol()
                        } else {
                            break
                        }
                    }
                    if (i >= n) throw IllegalStateException("Unterminated TOML array")
                    if (raw[i] == ']') {
                        i++
                        return
                    }
                    parseValue(boundPath = null)
                    while (i < n) {
                        if (isHorizWs(raw[i])) {
                            i++
                        } else if (consumeNewline()) {
                            // continue
                        } else if (raw[i] == '#') {
                            skipCommentToEol()
                        } else {
                            break
                        }
                    }
                    if (i >= n) throw IllegalStateException("Unterminated TOML array")
                    if (raw[i] == ',') {
                        i++
                    } else if (raw[i] == ']') {
                        i++
                        return
                    } else {
                        throw IllegalStateException("Expected ',' or ']' in TOML array at $i")
                    }
                }
            }

            private fun parseInlineTable(boundPath: List<TomlScopedSegment>?) {
                i++ // {
                if (boundPath != null) {
                    sealedInlineTables.add(boundPath)
                }
                val localDottedTables = HashSet<List<String>>()
                val localDefinedValues = HashSet<List<String>>()
                val localSealedTables = HashSet<List<String>>()

                while (true) {
                    skipHorizWs()
                    if (i >= n) throw IllegalStateException("Unterminated TOML inline table")
                    if (raw[i] == '}') {
                        i++
                        return
                    }
                    val subKey = parseKeyPath()
                    if (boundPath == rootMcpServersScopedPath) {
                        unmanagedMcpIds.add(subKey.first())
                    }
                    if (subKey.size > 1) {
                        val prefix = ArrayList<String>(subKey.size - 1)
                        for (k in 0 until subKey.lastIndex) {
                            prefix += subKey[k]
                            val prefixCopy = prefix.toList()
                            if (prefixCopy in localSealedTables) {
                                throw IllegalStateException("Cannot extend inline table '${formatPath(prefixCopy)}'")
                            }
                            if (prefixCopy in localDefinedValues) {
                                throw IllegalStateException("Duplicate key in TOML inline table: ${formatPath(prefixCopy)}")
                            }
                            localDottedTables.add(prefixCopy)
                            if (boundPath != null) {
                                sealedInlineTables.add(boundPath + prefixCopy.map { TomlScopedSegment(it) })
                            }
                        }
                    }
                    if (!localDefinedValues.add(subKey) || subKey in localDottedTables) {
                        throw IllegalStateException("Duplicate key in TOML inline table: ${formatPath(subKey)}")
                    }
                    skipHorizWs()
                    if (i >= n || raw[i] != '=') {
                        throw IllegalStateException("Expected '=' in TOML inline table")
                    }
                    i++
                    skipHorizWs()
                    val childBound = boundPath?.let { it + subKey.map { seg -> TomlScopedSegment(seg) } }
                    val isChildInline = parseValue(boundPath = childBound)
                    if (isChildInline) {
                        localSealedTables.add(subKey)
                    }
                    if (childBound != null) {
                        definedValues.add(childBound)
                    }
                    skipHorizWs()
                    if (i >= n) throw IllegalStateException("Unterminated TOML inline table")
                    if (raw[i] == ',') {
                        i++
                        skipHorizWs()
                        if (i < n && raw[i] == '}') {
                            i++
                            return
                        }
                    } else if (raw[i] == '}') {
                        i++
                        return
                    } else {
                        throw IllegalStateException("Expected ',' or '}' in TOML inline table")
                    }
                }
            }

            /** Returns true if the parsed value was an inline table `{ ... }`. */
            private fun parseValue(boundPath: List<TomlScopedSegment>?): Boolean {
                if (i >= n) throw IllegalStateException("Expected TOML value")
                return when {
                    raw.startsWith("\"\"\"", i) -> {
                        parseMultilineBasicString()
                        false
                    }
                    raw[i] == '"' -> {
                        parseBasicString()
                        false
                    }
                    raw.startsWith("'''", i) -> {
                        parseMultilineLiteralString()
                        false
                    }
                    raw[i] == '\'' -> {
                        parseLiteralString()
                        false
                    }
                    raw[i] == '[' -> {
                        parseArray()
                        false
                    }
                    raw[i] == '{' -> {
                        parseInlineTable(boundPath)
                        true
                    }
                    else -> {
                        val start = i
                        while (i < n && raw[i] != '#' && raw[i] != '\n' && raw[i] != '\r' &&
                            raw[i] != ',' && raw[i] != ']' && raw[i] != '}'
                        ) {
                            if (raw[i] == '"' || raw[i] == '\'' || raw[i] == '=') {
                                throw IllegalStateException("Unexpected '${raw[i]}' in TOML scalar at $i")
                            }
                            i++
                        }
                        val scalar = raw.substring(start, i).trim()
                        if (scalar.isEmpty()) throw IllegalStateException("Empty TOML scalar at $start")
                        false
                    }
                }
            }

            private fun resolveHeaderPath(rawPath: List<String>, isArray: Boolean): List<TomlScopedSegment> {
                val scoped = ArrayList<TomlScopedSegment>(rawPath.size)
                for (idx in rawPath.indices) {
                    val seg = rawPath[idx]
                    val candidate = scoped + TomlScopedSegment(seg)
                    val isLast = idx == rawPath.lastIndex
                    if (isLast && isArray) {
                        if (candidate in sealedInlineTables) {
                            throw IllegalStateException("Cannot extend inline table '${formatPath(rawPath)}'")
                        }
                        if (candidate in explicitStandardTables ||
                            candidate in dottedDefinedTables ||
                            candidate in definedValues ||
                            candidate in implicitSuperTables
                        ) {
                            throw IllegalStateException("Duplicate TOML table path: ${formatPath(rawPath)}")
                        }
                        val nextIndex = (arrayTableCounts[candidate] ?: -1) + 1
                        arrayTableCounts[candidate] = nextIndex
                        scoped += TomlScopedSegment(seg, nextIndex)
                    } else if (!isLast && candidate in arrayTableCounts) {
                        scoped += TomlScopedSegment(seg, arrayTableCounts.getValue(candidate))
                    } else if (isLast && candidate in arrayTableCounts) {
                        throw IllegalStateException("Duplicate TOML table path: ${formatPath(rawPath)}")
                    } else {
                        if (candidate in sealedInlineTables) {
                            throw IllegalStateException(
                                "Cannot extend inline table '${formatPath(rawPath.subList(0, idx + 1))}'",
                            )
                        }
                        if (!isLast && candidate in definedValues) {
                            throw IllegalStateException(
                                "Cannot extend non-table value '${formatPath(rawPath.subList(0, idx + 1))}'",
                            )
                        }
                        if (!isLast) {
                            implicitSuperTables.add(candidate)
                        }
                        scoped += TomlScopedSegment(seg)
                    }
                }
                return scoped
            }

            fun analyze(): TomlAnalysis {
                var currentScopedTable = emptyList<TomlScopedSegment>()
                var currentRawTable = emptyList<String>()

                while (i < n) {
                    skipHorizWs()
                    if (i >= n) break
                    if (raw[i] == '#') {
                        skipCommentToEol()
                        consumeNewline()
                        continue
                    }
                    if (consumeNewline()) continue

                    if (raw[i] == '[') {
                        val isArray = i + 1 < n && raw[i + 1] == '['
                        i += if (isArray) 2 else 1
                        skipHorizWs()
                        val headerPath = parseKeyPath()
                        skipHorizWs()
                        if (isArray) {
                            if (i + 1 >= n || raw[i] != ']' || raw[i + 1] != ']') {
                                throw IllegalStateException("Malformed TOML array table header")
                            }
                            i += 2
                        } else {
                            if (i >= n || raw[i] != ']') {
                                throw IllegalStateException("Malformed TOML table header")
                            }
                            i += 1
                        }
                        skipHorizWs()
                        skipCommentToEol()
                        if (i < n && !consumeNewline()) {
                            throw IllegalStateException("Trailing characters after TOML table header")
                        }
                        val scopedHeader = resolveHeaderPath(headerPath, isArray)
                        if (!isArray) {
                            if (!explicitStandardTables.add(scopedHeader) ||
                                scopedHeader in dottedDefinedTables ||
                                scopedHeader in definedValues ||
                                scopedHeader in sealedInlineTables
                            ) {
                                throw IllegalStateException("Duplicate TOML table path: ${formatPath(headerPath)}")
                            }
                        }
                        if (headerPath.size >= 2 && headerPath[0] == "mcp_servers" &&
                            scopedHeader.firstOrNull()?.arrayIndex == null
                        ) {
                            unmanagedMcpIds.add(headerPath[1])
                        }
                        currentScopedTable = scopedHeader
                        currentRawTable = headerPath
                    } else {
                        val keyPath = parseKeyPath()
                        skipHorizWs()
                        if (i >= n || raw[i] != '=') {
                            throw IllegalStateException("Expected '=' after TOML key ${formatPath(keyPath)}")
                        }
                        i++
                        skipHorizWs()

                        val scopedKeyTail = keyPath.map { TomlScopedSegment(it) }
                        if (keyPath.size > 1) {
                            var prefix = currentScopedTable
                            for (seg in scopedKeyTail.dropLast(1)) {
                                prefix = prefix + seg
                                if (prefix in sealedInlineTables) {
                                    throw IllegalStateException("Cannot extend inline table '${formatScopedPath(prefix)}'")
                                }
                                if (prefix in definedValues ||
                                    prefix in arrayTableCounts ||
                                    prefix in explicitStandardTables ||
                                    prefix in implicitSuperTables
                                ) {
                                    throw IllegalStateException("Duplicate TOML table path: ${formatScopedPath(prefix)}")
                                }
                                dottedDefinedTables.add(prefix)
                            }
                        }

                        val fullScopedPath = currentScopedTable + scopedKeyTail
                        if (fullScopedPath in sealedInlineTables) {
                            throw IllegalStateException("Cannot extend inline table '${formatScopedPath(fullScopedPath)}'")
                        }
                        if (!definedValues.add(fullScopedPath) ||
                            fullScopedPath in explicitStandardTables ||
                            fullScopedPath in dottedDefinedTables ||
                            fullScopedPath in implicitSuperTables ||
                            fullScopedPath in arrayTableCounts
                        ) {
                            throw IllegalStateException("Duplicate TOML key: ${formatScopedPath(fullScopedPath)}")
                        }

                        parseValue(boundPath = fullScopedPath)
                        skipHorizWs()
                        skipCommentToEol()
                        if (i < n && !consumeNewline()) {
                            throw IllegalStateException("Trailing characters after TOML key-value statement")
                        }

                        val isRootOrNonArray = currentScopedTable.none { it.arrayIndex != null }
                        if (isRootOrNonArray) {
                            val fullRawPath = currentRawTable + keyPath
                            if (fullRawPath.size >= 2 && fullRawPath[0] == "mcp_servers") {
                                unmanagedMcpIds.add(fullRawPath[1])
                            }
                        }
                    }
                }

                val rootMcpSealed = rootMcpServersScopedPath in sealedInlineTables
                val rootMcpIsArray = rootMcpServersScopedPath in arrayTableCounts
                val rootMcpNonTable = !rootMcpSealed && rootMcpServersScopedPath in definedValues
                return TomlAnalysis(
                    unmanagedMcpIds = unmanagedMcpIds,
                    rootMcpServersSealedByInline = rootMcpSealed,
                    rootMcpServersNonTable = rootMcpNonTable,
                    rootMcpServersIsArrayOfTables = rootMcpIsArray,
                )
            }
        }

        private fun skipTomlWhitespace(s: String, start: Int): Int {
            var i = start
            while (i < s.length && (s[i] == ' ' || s[i] == '\t')) i++
            return i
        }

        private fun parseTomlBasicString(s: String, start: Int): Pair<String, Int>? {
            if (start >= s.length || s[start] != '"') return null
            val sb = StringBuilder()
            var i = start + 1
            while (i < s.length) {
                val c = s[i]
                when {
                    c == '"' -> return sb.toString() to (i + 1)
                    c == '\n' || c == '\r' -> return null
                    c == '\\' -> {
                        if (i + 1 >= s.length) return null
                        when (val esc = s[i + 1]) {
                            '"' -> { sb.append('"'); i += 2 }
                            '\\' -> { sb.append('\\'); i += 2 }
                            'b' -> { sb.append('\b'); i += 2 }
                            'f' -> { sb.append('\u000C'); i += 2 }
                            'n' -> { sb.append('\n'); i += 2 }
                            'r' -> { sb.append('\r'); i += 2 }
                            't' -> { sb.append('\t'); i += 2 }
                            'u' -> {
                                if (i + 6 > s.length) return null
                                val cp = s.substring(i + 2, i + 6).toIntOrNull(16) ?: return null
                                sb.append(cp.toChar())
                                i += 6
                            }
                            'U' -> {
                                if (i + 10 > s.length) return null
                                val cp = s.substring(i + 2, i + 10).toIntOrNull(16) ?: return null
                                if (!Character.isValidCodePoint(cp)) return null
                                sb.append(Character.toChars(cp))
                                i += 10
                            }
                            else -> return null
                        }
                    }
                    else -> { sb.append(c); i++ }
                }
            }
            return null
        }

        private fun parseTomlLiteralString(s: String, start: Int): Pair<String, Int>? {
            if (start >= s.length || s[start] != '\'') return null
            var i = start + 1
            while (i < s.length) {
                val c = s[i]
                if (c == '\'') return s.substring(start + 1, i) to (i + 1)
                if (c == '\n' || c == '\r') return null
                i++
            }
            return null
        }

        private fun allocateUniqueTomlMcpId(baseId: String, usedIds: Set<String>): String {
            if (baseId !in usedIds) return baseId
            val prefixed = if (baseId.startsWith("ccswitch_")) baseId else "ccswitch_$baseId"
            if (prefixed !in usedIds) return prefixed
            var n = 2
            while ("${prefixed}_$n" in usedIds) n++
            return "${prefixed}_$n"
        }

        private fun renderMcpServerTomlBlock(
            safeId: String,
            server: McpServerEntry,
            transport: String,
            eol: String = "\n",
        ): String =
            buildString {
                append("[mcp_servers.$safeId]").append(eol)
                if (transport == TRANSPORT_HTTP || transport == TRANSPORT_SSE) {
                    append("url = \"${escapeTomlString(server.url.trim())}\"").append(eol)
                    val effectiveHeaders = if (server.headers.isNotEmpty()) server.headers else server.env
                    val nonEmptyHeaders = effectiveHeaders.entries
                        .filter { (k, v) -> k.isNotBlank() && v.isNotBlank() }
                        .sortedBy { it.key }
                    if (nonEmptyHeaders.isNotEmpty()) {
                        append("[mcp_servers.$safeId.http_headers]").append(eol)
                        for ((k, v) in nonEmptyHeaders) {
                            append("${formatTomlKey(k.trim())} = \"${escapeTomlString(v)}\"").append(eol)
                        }
                    }
                } else {
                    append("command = \"${escapeTomlString(server.command.trim())}\"").append(eol)
                    if (server.args.isNotEmpty()) {
                        val renderedArgs = server.args.joinToString(", ") { "\"${escapeTomlString(it)}\"" }
                        append("args = [$renderedArgs]").append(eol)
                    }
                    val nonEmptyEnv = server.env.entries
                        .filter { (k, v) -> k.isNotBlank() && v.isNotBlank() }
                        .sortedBy { it.key }
                    if (nonEmptyEnv.isNotEmpty()) {
                        append("[mcp_servers.$safeId.env]").append(eol)
                        for ((k, v) in nonEmptyEnv) {
                            append("${formatTomlKey(k.trim())} = \"${escapeTomlString(v)}\"").append(eol)
                        }
                    }
                }
            }

        // ── Local Skills Helpers ─────────────────────────────────────────────────────────────

        /**
         * Scans `<root>/skills/&#42;/SKILL.md` and `<root>/.agents/skills/&#42;/SKILL.md`
         * across [roots] with bounded limits and canonical path-traversal/symlink checks.
         */
        fun scanLocalSkills(roots: List<File>): List<LocalSkillEntry> {
            val found = mutableListOf<LocalSkillEntry>()
            val seenFiles = HashSet<String>()
            for (root in roots.take(MAX_SCAN_ROOTS)) {
                if (found.size >= MAX_SCAN_SKILLS) break
                val canonicalRoot = runCatching { root.canonicalFile }.getOrNull() ?: continue
                if (!canonicalRoot.isDirectory) continue
                val skillBases = listOf(
                    File(canonicalRoot, "skills"),
                    File(canonicalRoot, ".agents/skills"),
                )
                for (skillsBase in skillBases) {
                    if (found.size >= MAX_SCAN_SKILLS) break
                    if (!skillsBase.isDirectory) continue
                    val canonicalBase = runCatching { skillsBase.canonicalFile }.getOrNull() ?: continue
                    if (!isDescendantPath(canonicalRoot, canonicalBase)) continue
                    val children = canonicalBase.listFiles()?.sortedBy { it.name } ?: continue
                    for (child in children) {
                        if (found.size >= MAX_SCAN_SKILLS) break
                        if (!child.isDirectory) continue
                        if (child.name == "." || child.name == ".." || '/' in child.name || '\\' in child.name) continue
                        val canonicalChild = runCatching { child.canonicalFile }.getOrNull() ?: continue
                        if (!isDescendantPath(canonicalBase, canonicalChild)) continue
                        val skillFile = File(canonicalChild, "SKILL.md")
                        if (!skillFile.isFile) continue
                        val canonicalSkill = runCatching { skillFile.canonicalFile }.getOrNull() ?: continue
                        if (!isDescendantPath(canonicalChild, canonicalSkill)) continue
                        if (!seenFiles.add(canonicalSkill.path)) continue
                        val text = readBoundedUtf8(canonicalSkill, MAX_SKILL_FILE_BYTES)
                        val (fmName, fmDesc) = parseSkillFrontmatter(text)
                        found += LocalSkillEntry(
                            slug = child.name,
                            name = fmName.ifBlank { child.name },
                            description = fmDesc,
                            skillDirPath = canonicalChild.absolutePath,
                            skillFilePath = canonicalSkill.absolutePath,
                            rootPath = canonicalRoot.absolutePath,
                            sizeBytes = canonicalSkill.length(),
                            lastModifiedMs = canonicalSkill.lastModified(),
                        )
                    }
                }
            }
            return found.sortedWith(
                compareBy<LocalSkillEntry>(
                    { it.name.lowercase(Locale.ROOT) },
                    { it.slug.lowercase(Locale.ROOT) },
                    { it.skillFilePath },
                ),
            )
        }

        /**
         * Validates [slug] (`[a-z0-9-]{2,48}`, no leading/trailing `-`) and exclusively creates
         * `<skillsDir>/<slug>/SKILL.md` with YAML frontmatter. Fails with
         * [FileAlreadyExistsException] if a skill with the same slug already exists.
         */
        fun createLocalSkill(
            skillsDir: File,
            slug: String,
            name: String,
            description: String,
            body: String,
        ): Result<File> = runCatching {
            val cleanSlug = slug.trim()
            require(SKILL_SLUG_REGEX.matches(cleanSlug)) {
                "Invalid skill slug '$slug': must match [a-z0-9-]{2,48} without leading/trailing hyphens"
            }
            if (skillsDir.exists() && !skillsDir.isDirectory) {
                throw IllegalArgumentException("Skills path is not a directory: ${skillsDir.path}")
            }
            if (!skillsDir.exists()) skillsDir.mkdirs()
            val canonicalBase = skillsDir.canonicalFile
            val skillDir = File(canonicalBase, cleanSlug)
            if (Files.isSymbolicLink(skillDir.toPath())) {
                throw IllegalArgumentException("Skill directory cannot be a symbolic link")
            }
            val canonicalDir = skillDir.canonicalFile
            require(isDescendantPath(canonicalBase, canonicalDir)) {
                "Skill directory escapes allowed skills root"
            }
            val createdDir = if (!canonicalDir.exists()) canonicalDir.mkdir() else false
            if (!canonicalDir.isDirectory) {
                throw IllegalArgumentException("Skill path is not a directory: ${canonicalDir.path}")
            }
            val skillFile = File(canonicalDir, "SKILL.md")
            if (Files.exists(skillFile.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                throw FileAlreadyExistsException("Skill already exists: $cleanSlug")
            }
            val canonicalFile = skillFile.canonicalFile
            require(isDescendantPath(canonicalDir, canonicalFile)) {
                "Skill file escapes skill directory"
            }
            val cleanName = name.trim().ifBlank { cleanSlug }
            val cleanDesc = description.trim()
            val cleanBody = body.trim()
            val markdown = buildString {
                appendLine("---")
                appendLine("name: ${formatYamlScalar(cleanName)}")
                appendLine("description: ${formatYamlScalar(cleanDesc)}")
                appendLine("---")
                if (cleanBody.isNotEmpty()) {
                    appendLine()
                    appendLine(cleanBody)
                }
            }
            val bytes = markdown.toByteArray(Charsets.UTF_8)
            var createdFile = false
            try {
                Files.newOutputStream(
                    canonicalFile.toPath(),
                    StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE,
                ).use { out ->
                    createdFile = true
                    out.write(bytes)
                    out.flush()
                }
            } catch (_: FileAlreadyExistsException) {
                throw FileAlreadyExistsException("Skill already exists: $cleanSlug")
            } catch (t: Throwable) {
                if (createdFile) runCatching { Files.deleteIfExists(canonicalFile.toPath()) }
                if (createdDir) runCatching { canonicalDir.delete() }
                throw t
            }
            canonicalFile
        }

        /**
         * Safely deletes [skillDir] ONLY if it is a non-symlink skill directory containing `SKILL.md`
         * that sits strictly inside one of [allowedRoots] (either directly under an allowed skills dir,
         * or under `<allowedRoot>/skills` / `<allowedRoot>/.agents/skills`).
         */
        fun deleteLocalSkill(skillDir: File, allowedRoots: List<File>): Boolean {
            if (allowedRoots.isEmpty()) return false
            if (runCatching { skillDir.toPath().any { it.toString() == ".." } }.getOrDefault(true)) return false
            if (!skillDir.exists() || !skillDir.isDirectory) return false
            if (runCatching { Files.isSymbolicLink(skillDir.toPath()) }.getOrDefault(true)) return false
            val canonicalTarget = runCatching { skillDir.canonicalFile }.getOrNull() ?: return false
            if (!File(canonicalTarget, "SKILL.md").isFile) return false

            val targetParent = canonicalTarget.parentFile ?: return false
            val insideAllowed = allowedRoots.any { root ->
                val canonicalRoot = runCatching { root.canonicalFile }.getOrNull() ?: return@any false
                if (!canonicalRoot.isDirectory) return@any false
                val allowedSkillBases = listOf(
                    canonicalRoot,
                    File(canonicalRoot, "skills").canonicalFile,
                    File(canonicalRoot, ".agents/skills").canonicalFile,
                )
                allowedSkillBases.any { base ->
                    targetParent.toPath() == base.toPath() && isDescendantPath(base, canonicalTarget)
                }
            }
            if (!insideAllowed) return false
            return deleteTreeSafely(canonicalTarget)
        }

        internal fun parseSkillFrontmatter(markdown: String): Pair<String, String> {
            val cleaned = markdown.removePrefix("\uFEFF").replace("\r\n", "\n")
            val lines = cleaned.split('\n')
            if (lines.isEmpty() || lines.first().trim() != "---") return "" to ""
            val endIdx = lines.drop(1).indexOfFirst { it.trim() == "---" }.let { if (it < 0) -1 else it + 1 }
            if (endIdx <= 1) return "" to ""

            var name = ""
            var description = ""
            var i = 1
            while (i < endIdx) {
                val line = lines[i]
                val colonIdx = line.indexOf(':')
                if (colonIdx > 0 && !line.first().isWhitespace()) {
                    val key = line.substring(0, colonIdx).trim().lowercase(Locale.ROOT)
                    var value = line.substring(colonIdx + 1).trim()
                    if (value == "|" || value == ">" || value == "|-" || value == ">-") {
                        val blockLines = mutableListOf<String>()
                        var j = i + 1
                        while (j < endIdx && (lines[j].startsWith(" ") || lines[j].startsWith("\t") || lines[j].isBlank())) {
                            blockLines += lines[j].trim()
                            j++
                        }
                        value = blockLines.filter { it.isNotEmpty() }.joinToString(" ")
                        i = j - 1
                    } else {
                        value = unquoteYamlScalar(value)
                    }
                    when (key) {
                        "name" -> name = value
                        "description" -> description = value
                    }
                }
                i++
            }
            return name to description
        }

        private fun unquoteYamlScalar(raw: String): String {
            val trimmed = raw.trim()
            if (trimmed.length >= 2 && trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
                val inner = trimmed.substring(1, trimmed.length - 1)
                return buildString(inner.length) {
                    var idx = 0
                    while (idx < inner.length) {
                        val c = inner[idx]
                        if (c == '\\' && idx + 1 < inner.length) {
                            when (inner[idx + 1]) {
                                '"' -> append('"')
                                '\\' -> append('\\')
                                'n' -> append('\n')
                                't' -> append('\t')
                                'r' -> append('\r')
                                else -> append(inner[idx + 1])
                            }
                            idx += 2
                        } else {
                            append(c)
                            idx++
                        }
                    }
                }
            }
            if (trimmed.length >= 2 && trimmed.startsWith("'") && trimmed.endsWith("'")) {
                return trimmed.substring(1, trimmed.length - 1).replace("''", "'")
            }
            return trimmed
        }

        private fun formatYamlScalar(raw: String): String {
            val singleLine = raw.replace('\r', ' ').replace('\n', ' ').trim()
            val needsQuoting = singleLine.isEmpty() ||
                singleLine.any { it in setOf(':', '#', '"', '\'', '{', '}', '[', ']', ',', '&', '*', '!', '|', '>', '%', '@', '`', '\\') } ||
                singleLine.startsWith("-") || singleLine.startsWith("?")
            if (!needsQuoting) return singleLine
            val escaped = singleLine.replace("\\", "\\\\").replace("\"", "\\\"")
            return "\"$escaped\""
        }

        private fun isDescendantPath(parent: File, child: File): Boolean {
            val parentPath = parent.toPath().normalize()
            val childPath = child.toPath().normalize()
            return childPath.startsWith(parentPath) && childPath != parentPath
        }

        private fun readBoundedUtf8(file: File, maxBytes: Int): String = runCatching {
            file.inputStream().use { input ->
                val buf = ByteArray(maxBytes)
                var total = 0
                while (total < maxBytes) {
                    val n = input.read(buf, total, maxBytes - total)
                    if (n <= 0) break
                    total += n
                }
                String(buf, 0, total, Charsets.UTF_8)
            }
        }.getOrDefault("")

        private fun deleteTreeSafely(dir: File): Boolean {
            if (runCatching { Files.isSymbolicLink(dir.toPath()) }.getOrDefault(false)) {
                return runCatching { Files.deleteIfExists(dir.toPath()) }.getOrDefault(false)
            }
            val children = dir.listFiles()
            if (children != null) {
                for (child in children) {
                    if (runCatching { Files.isSymbolicLink(child.toPath()) }.getOrDefault(false)) {
                        runCatching { Files.deleteIfExists(child.toPath()) }
                    } else if (child.isDirectory) {
                        deleteTreeSafely(child)
                    } else {
                        runCatching { child.delete() }
                    }
                }
            }
            return runCatching { dir.delete() }.getOrDefault(false)
        }
    }
}
