/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.core.v2

import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable

/**
 * Shared `sol.v1`-aligned frontend contract between Backend (`:sol-core` / `:app`)
 * and Frontend Jetpack Compose (`:ui`).
 *
 * Design principles:
 * - `:ui` depends ONLY on this port + `SolTokens.kt` + `strings/{en,zh-Hans}.json`.
 * - Engine/system text uses [LocalizedText.code] + [LocalizedText.args] so EN and zh-Hans
 *   never mix hardcoded languages (resolving GitHub Issue #7 structurally).
 * - Identical model works seamlessly in BOTH On-Device Standalone Mode ([SolLocalFrontendPort])
 *   and Cross-Device Hub Sync Mode ([SolHubV1Client]).
 */

@Serializable
data class LocalizedText(
    val code: String? = null,
    val args: Map<String, String> = emptyMap(),
    val text: String? = null,
    val lang: String? = null,
) {
    companion object {
        fun literal(text: String, lang: String = "en") = LocalizedText(text = text, lang = lang)
        fun key(code: String, args: Map<String, String> = emptyMap()) = LocalizedText(code = code, args = args)
    }
}

@Serializable
data class MoneyAmount(
    val value: String,
    val currency: String,
)

@Serializable
data class ApprovalFact(
    val label: LocalizedText,
    val value: String,
)

@Serializable
data class ApprovalView(
    val id: String,
    val runId: String,
    val stepIndex: Int = 0,
    val kind: String = "payment", // payment | send | delete | credential | shell | system
    val affordance: String = "slide", // slide | tap
    val action: LocalizedText,
    val facts: List<ApprovalFact> = emptyList(),
    val amount: MoneyAmount? = null,
    val appLabel: String = "",
    val digest: String,
    val rule: String,
    val requiresPresence: Boolean = true,
    val evidenceFrameUrl: String? = null,
    val createdAt: Long = 0L,
    val status: String = "pending", // pending | approved | denied | expired | superseded
)

@Serializable
data class RunStepView(
    val index: Int,
    val state: String, // ok | active | waiting | failed | skipped
    val op: String,
    val target: String,
    val app: String = "",
    val effect: LocalizedText? = null,
    val durationMs: Long = 0L,
)

@Serializable
data class RunView(
    val id: String,
    val task: String,
    val title: LocalizedText,
    val status: String, // queued | running | waiting_approval | paused | done | failed | denied | cancelled
    val targetDeviceId: String = "this-phone",
    val where: String = "background", // background | foreground | desktop
    val doneSteps: Int = 0,
    val totalSteps: Int? = null,
    val steps: List<RunStepView> = emptyList(),
    val summary: LocalizedText? = null,
    val createdAt: Long = 0L,
    val endedAt: Long? = null,
)

@Serializable
data class ThreadMediaView(
    val kind: String, // image | video | file
    val fileId: String,
    val url: String,
    val title: String = "",
    val locationGuide: String = "",
    val savedToGallery: Boolean = false,
)

@Serializable
data class ThreadMessageView(
    val id: String,
    val role: String, // user | assistant | system
    val text: String,
    val runId: String? = null,
    val createdAt: Long = 0L,
    val media: List<ThreadMediaView> = emptyList(),
)

@Serializable
data class SkillSummaryView(
    val id: String,
    val title: LocalizedText,
    val app: String = "",
    val stepCount: Int = 0,
    val enabled: Boolean = true,
    val gated: Boolean = false,
    val lastUsedAt: Long? = null,
)

@Serializable
data class ModelConfigView(
    val id: String,
    val label: String,
    val baseUrl: String,
    val protocol: String = "openai", // openai | anthropic | gemini | ollama
    val tier: String = "fast", // fast | strong
    val vision: Boolean = false,
    val hasKey: Boolean = false,
    val lastTtftMs: Long? = null,
    val isDefaultFast: Boolean = false,
    val isDefaultStrong: Boolean = false,
)

@Serializable
data class DeviceView(
    val id: String,
    val name: String,
    val kind: String = "phone", // phone | desktop | emulator
    val online: Boolean = true,
    val batteryPct: Int? = null,
)

@Serializable
data class PolicyRuleView(
    val id: String,
    val category: String, // payment | transfer | send | delete | credential | shell
    val mode: String, // always_slide | always_ask | allow | deny
)

@Serializable
data class SettingsView(
    val language: String = "auto", // auto | en | zh-Hans
    val script: String = "auto", // auto | dawn | day | dusk | night | mono
    val thinkingIntensity: String = "auto", // auto | low | medium | high
    val hedgingEnabled: Boolean = false,
    val voiceHandsFree: Boolean = false,
    val hubUrl: String = "",
)

@Serializable
data class HubLinkStatus(
    val mode: String = "local", // local | hub_live | reconnecting
    val hubName: String = "",
    val hubUrl: String = "",
    val lastError: String? = null,
)

/**
 * Native v0.2.0 on-device superpower tools preserved 100% inside `:app` and launchable
 * cleanly from the `:ui` Tools screen without leaking Android internals into `:ui`.
 */
@Serializable
enum class NativeToolKind {
    VOICE_HOLD_TO_TALK,
    BACKGROUND_SPACE_PIP,
    COMPANIONS_3D,
    HIRES_AUDIO_STUDIO,
    OFFLINE_MAP,
    NATIVE_OFFICE,
    AI_PHONE_CALLS,
    CAR_MODE,
    OFFLINE_VOICE_ASR,
    CLASSIC_WORKSPACE,
}

@Serializable
data class SolUiState(
    val link: HubLinkStatus = HubLinkStatus(),
    val runsActive: List<RunView> = emptyList(),
    val runsRecent: List<RunView> = emptyList(),
    val approvalsPending: List<ApprovalView> = emptyList(),
    val thread: List<ThreadMessageView> = emptyList(),
    val memoryFiles: List<SolMarkdownMemoryStore.MemoryFile> = emptyList(),
    val memoryItems: List<SolMarkdownMemoryStore.MemoryItem> = emptyList(),
    val routines: List<SolMarkdownMemoryStore.RoutineRecord> = emptyList(),
    val skills: List<SkillSummaryView> = emptyList(),
    val models: List<ModelConfigView> = emptyList(),
    val devices: List<DeviceView> = emptyList(),
    val policy: List<PolicyRuleView> = emptyList(),
    val vault: List<SolVaultEntryMeta> = emptyList(),
    val settings: SettingsView = SettingsView(),
    val voiceListening: Boolean = false,
    val voiceTranscript: String = "",
)

@Serializable
data class ModelTestResult(
    val ok: Boolean,
    val ttftMs: Long = 0L,
    val latencyMs: Long = 0L,
    val errorMessage: String? = null,
)

/**
 * Single interface consumed by Jetpack Compose `:ui`.
 * All methods are suspend-safe and update [state] reactively.
 */
interface SolFrontendPort {
    val state: StateFlow<SolUiState>

    // Unified Thread & Detached Runs
    suspend fun sendMessage(text: String): Result<RunView?>
    suspend fun startRun(task: String, targetDeviceId: String? = null): Result<RunView>
    suspend fun pauseRun(runId: String): Result<Unit>
    suspend fun resumeRun(runId: String): Result<Unit>
    suspend fun cancelRun(runId: String): Result<Unit>
    suspend fun steerRun(runId: String, instruction: String): Result<Unit>
    suspend fun deleteRun(runId: String): Result<Unit>

    // Parked Sentinel Approvals (presence enforced for payment/transfer/delete)
    suspend fun decideApproval(
        approvalId: String,
        approve: Boolean,
        digest: String,
        presence: String = "local_slide", // local_slide | biometric | device_credential
    ): Result<ApprovalView>

    // Transparent Markdown Memory OS
    suspend fun loadMemoryFile(name: String): Result<SolMarkdownMemoryStore.MemoryFile>
    suspend fun saveMemoryFile(name: String, content: String, etag: String): Result<SolMarkdownMemoryStore.MemoryFile>
    suspend fun addMemoryItem(text: String, topic: String = "General", file: String = "MEMORY.md"): Result<SolMarkdownMemoryStore.MemoryItem>
    suspend fun confirmMemoryItem(id: String): Result<SolMarkdownMemoryStore.MemoryItem>
    suspend fun deleteMemoryItem(id: String): Result<SolMarkdownMemoryStore.UndoReceipt>
    suspend fun undoMemory(undoToken: String): Result<SolMarkdownMemoryStore.MemoryItem>

    // Routines & Compiled Skills
    suspend fun createRoutine(title: String, task: String, scheduleText: String): Result<SolMarkdownMemoryStore.RoutineRecord>
    suspend fun toggleRoutine(id: String, enabled: Boolean): Result<Unit>
    suspend fun runRoutineNow(id: String): Result<RunView>
    suspend fun deleteRoutine(id: String): Result<Unit>

    suspend fun runSkillNow(id: String): Result<RunView>
    suspend fun toggleSkill(id: String, enabled: Boolean): Result<Unit>
    suspend fun deleteSkill(id: String): Result<SolMarkdownMemoryStore.UndoReceipt>
    suspend fun undoSkill(undoToken: String): Result<SkillSummaryView>

    // BYO-Models, Policy, Zero-Leak Vault, Settings
    suspend fun addModel(
        id: String,
        label: String,
        baseUrl: String,
        apiKey: String,
        protocol: String = "openai",
        tier: String = "fast",
        vision: Boolean = false,
    ): Result<ModelConfigView>
    suspend fun deleteModel(id: String): Result<Unit>
    suspend fun testModel(id: String): Result<ModelTestResult>
    suspend fun setDefaultModels(fastId: String?, strongId: String?): Result<Unit>

    suspend fun updatePolicy(rules: List<PolicyRuleView>): Result<Unit>
    suspend fun putVaultSecret(name: String, kind: String, secretValue: String): Result<SolVaultEntryMeta>
    suspend fun deleteVaultSecret(name: String): Result<Unit>
    suspend fun updateSettings(
        language: String? = null,
        script: String? = null,
        thinkingIntensity: String? = null,
        hedgingEnabled: Boolean? = null,
        voiceHandsFree: Boolean? = null,
    ): Result<Unit>

    // Cross-Device Hub Sync (connect phone to Mac/Linux Go `sol.v1` Hub)
    suspend fun connectHub(baseUrl: String, bearerToken: String = ""): Result<Unit>
    suspend fun disconnectHub(): Result<Unit>

    // Voice & Native v0.2.0 Superpower Tool Bridge
    fun setVoiceListening(listening: Boolean, partialTranscript: String = "")
    fun openNativeTool(tool: NativeToolKind)
}
