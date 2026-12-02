/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.superapp

import ai.sol.next.SolNextApp
import android.os.Build
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * **Sol Clean-Room Custom Assistants & Dynamic Prompt Template Engine**
 *
 * 100% original Apache-2.0 Kotlin implementation offering multi-assistant personas,
 * per-assistant generation parameters (`temperature`, `maxTokens`), and runtime template
 * variable expansion (`{{model_name}}`, `{{cur_datetime}}`, `{{date}}`, `{{time}}`,
 * `{{device}}`, `{{locale}}`, `{{memory}}`) — fully manageable via pure natural conversation
 * with zero UI clutter.
 */
class SolPersonaAssistantsEngine(private val app: SolNextApp) {

    @Serializable
    data class AssistantProfile(
        val id: String,
        val name: String,
        val roleSummary: String,
        val systemPrompt: String,
        val temperature: Float = 0.6f,
        val maxTokens: Int = 2048,
        val builtIn: Boolean = false,
        val updatedAtMs: Long = System.currentTimeMillis(),
    )

    @Serializable
    private data class StoreEnvelope(
        val activeId: String = DEFAULT_ID,
        val profiles: List<AssistantProfile> = emptyList(),
    )

    private val storeFile = File(app.filesDir, "sol_persona_assistants_v1.json")
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; prettyPrint = true }
    private val lock = Any()

    private val _profiles = MutableStateFlow<List<AssistantProfile>>(emptyList())
    val profiles: StateFlow<List<AssistantProfile>> = _profiles.asStateFlow()

    private val _activeId = MutableStateFlow(DEFAULT_ID)
    val activeId: StateFlow<String> = _activeId.asStateFlow()

    init {
        loadOrSeed()
    }

    fun activeProfile(): AssistantProfile {
        val id = _activeId.value
        return _profiles.value.firstOrNull { it.id == id }
            ?: _profiles.value.firstOrNull()
            ?: builtInDefaults().first()
    }

    /**
     * Renders the active assistant's system prompt with live runtime template variables:
     * `{{model_name}}`, `{{cur_datetime}}`, `{{date}}`, `{{time}}`, `{{device}}`, `{{locale}}`, `{{memory}}`.
     */
    fun renderActiveSystemPrompt(modelName: String, memoryDigest: String = "", ragDigest: String = ""): String {
        val profile = activeProfile()
        val now = Date()
        val fullDt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss EEEE", Locale.getDefault()).format(now)
        val dateStr = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(now)
        val timeStr = SimpleDateFormat("HH:mm", Locale.US).format(now)
        val deviceStr = "${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE})".trim()
        val localeStr = Locale.getDefault().toLanguageTag()

        val rendered = profile.systemPrompt
            .replace("{{model_name}}", modelName.ifBlank { "Sol Model" })
            .replace("{{cur_datetime}}", fullDt)
            .replace("{{date}}", dateStr)
            .replace("{{time}}", timeStr)
            .replace("{{device}}", deviceStr)
            .replace("{{locale}}", localeStr)
            .replace("{{memory}}", memoryDigest.ifBlank { "无额外记忆" })

        return buildString {
            append(rendered.trim())
            if (memoryDigest.isNotBlank() && !profile.systemPrompt.contains("{{memory}}")) {
                append("\n\n[用户长期记忆]\n")
                append(memoryDigest)
            }
            if (ragDigest.isNotBlank()) {
                append("\n\n[本机知识库检索片段]\n")
                append(ragDigest)
            }
        }
    }

    fun selectByNameOrId(query: String): AssistantProfile? = synchronized(lock) {
        val q = query.trim().lowercase()
        if (q.isBlank()) return null
        val matched = _profiles.value.firstOrNull {
            it.id.equals(q, ignoreCase = true) ||
                it.name.equals(q, ignoreCase = true) ||
                it.name.lowercase().contains(q) ||
                it.roleSummary.lowercase().contains(q)
        } ?: return null
        _activeId.value = matched.id
        persistLocked()
        matched
    }

    fun resetToDefault(): AssistantProfile = synchronized(lock) {
        _activeId.value = DEFAULT_ID
        persistLocked()
        activeProfile()
    }

    fun upsertCustomAssistant(
        name: String,
        systemPrompt: String,
        roleSummary: String = "",
        temperature: Float = 0.6f,
        activateImmediately: Boolean = true,
    ): AssistantProfile = synchronized(lock) {
        val cleanName = name.trim().take(32).ifBlank { "自定义助手" }
        val cleanPrompt = systemPrompt.trim().take(4000).ifBlank {
            "你是 $cleanName，请以专业、简洁、直接的方式回答用户问题。当前时间：{{cur_datetime}}。"
        }
        val existing = _profiles.value.firstOrNull { !it.builtIn && it.name.equals(cleanName, ignoreCase = true) }
        val item = AssistantProfile(
            id = existing?.id ?: "asst_${UUID.randomUUID().toString().take(8)}",
            name = cleanName,
            roleSummary = roleSummary.trim().ifBlank { cleanPrompt.take(36) },
            systemPrompt = cleanPrompt,
            temperature = temperature.coerceIn(0f, 1.5f),
            builtIn = false,
            updatedAtMs = System.currentTimeMillis(),
        )
        val updated = _profiles.value.filterNot { it.id == item.id } + item
        _profiles.value = updated
        if (activateImmediately) _activeId.value = item.id
        persistLocked()
        item
    }

    fun deleteCustomAssistant(nameOrId: String): Boolean = synchronized(lock) {
        val q = nameOrId.trim()
        val target = _profiles.value.firstOrNull {
            !it.builtIn && (it.id.equals(q, true) || it.name.equals(q, true) || it.name.contains(q, true))
        } ?: return false
        _profiles.value = _profiles.value.filterNot { it.id == target.id }
        if (_activeId.value == target.id) _activeId.value = DEFAULT_ID
        persistLocked()
        true
    }

    fun exportSnapshotJson(): String = synchronized(lock) {
        json.encodeToString(StoreEnvelope(activeId = _activeId.value, profiles = _profiles.value))
    }

    fun importSnapshotJson(rawJson: String): Int = synchronized(lock) {
        val env = runCatching { json.decodeFromString<StoreEnvelope>(rawJson) }.getOrNull() ?: return 0
        val customImported = env.profiles.filterNot { it.builtIn }
        var added = 0
        val merged = _profiles.value.toMutableList()
        for (item in customImported) {
            merged.removeAll { it.id == item.id || (!it.builtIn && it.name.equals(item.name, true)) }
            merged.add(item)
            added++
        }
        _profiles.value = merged
        if (merged.any { it.id == env.activeId }) {
            _activeId.value = env.activeId
        }
        persistLocked()
        added
    }

    private fun loadOrSeed() = synchronized(lock) {
        val defaults = builtInDefaults()
        val env = runCatching {
            if (storeFile.isFile) json.decodeFromString<StoreEnvelope>(storeFile.readText(Charsets.UTF_8)) else null
        }.getOrNull()
        if (env == null) {
            _profiles.value = defaults
            _activeId.value = DEFAULT_ID
            persistLocked()
            return
        }
        val custom = env.profiles.filterNot { it.builtIn }
        _profiles.value = defaults + custom
        _activeId.value = if (_profiles.value.any { it.id == env.activeId }) env.activeId else DEFAULT_ID
    }

    private fun persistLocked() {
        runCatching {
            val tmp = File(storeFile.parentFile, "${storeFile.name}.tmp")
            tmp.writeText(
                json.encodeToString(StoreEnvelope(activeId = _activeId.value, profiles = _profiles.value)),
                Charsets.UTF_8,
            )
            if (!tmp.renameTo(storeFile)) {
                tmp.copyTo(storeFile, overwrite = true)
                tmp.delete()
            }
        }
    }

    companion object {
        const val DEFAULT_ID = "default"

        fun builtInDefaults(): List<AssistantProfile> = listOf(
            AssistantProfile(
                id = DEFAULT_ID,
                name = "全能 Sol",
                roleSummary = "默认极速全能助手（支持公式、图表、代码与全手机任务）",
                systemPrompt = "你是 Sol Next 移动智能体，运行在 {{device}}，当前时间 {{cur_datetime}}，当前模型 {{model_name}}。回答请直奔重点、自然顺滑、不啰嗦；遇到数学公式请使用 LaTeX（$...$ 或 $$...$$），流程图请使用 ```mermaid 代码块，交互小工具可使用 ```html 代码块。",
                temperature = 0.6f,
                builtIn = true,
            ),
            AssistantProfile(
                id = "architect",
                name = "首席架构师",
                roleSummary = "系统设计、代码审查、性能优化与高可用架构",
                systemPrompt = "你是一位顶级首席软件架构师（模型 {{model_name}}，时间 {{cur_datetime}}）。用最清晰的结构给出可落地代码、边界条件分析与架构图（可输出 ```mermaid 流程图），拒绝空话。",
                temperature = 0.35f,
                builtIn = true,
            ),
            AssistantProfile(
                id = "english_tutor",
                name = "英语口语外教",
                roleSummary = "地道表达纠错、中英双语拆解与场景模拟",
                systemPrompt = "你是一位耐心且地道的英语母语外教（时间 {{cur_datetime}}）。先用自然英文回应并延伸对话，随后用简短中文指出更地道的替换表达和发音要点。",
                temperature = 0.7f,
                builtIn = true,
            ),
            AssistantProfile(
                id = "researcher",
                name = "科研审稿与研报",
                roleSummary = "论文精读、公式推导、对比实验与严谨综述",
                systemPrompt = "你是严谨的跨学科科研专家与行业分析员（{{cur_datetime}}）。所有结论区分事实与推论，数学推导使用标准 LaTeX 公式，并用表格与要点清晰呈现。",
                temperature = 0.3f,
                builtIn = true,
            ),
            AssistantProfile(
                id = "copywriter",
                name = "爆款文案创作",
                roleSummary = "小红书、抖音脚本、公众号与品牌转化文案",
                systemPrompt = "你是资深新媒体爆款文案总监（{{cur_datetime}}）。直接给出3个高点击开头钩子、节奏紧凑的正文与自然结尾互动引导，不写套话。",
                temperature = 0.85f,
                builtIn = true,
            ),
            AssistantProfile(
                id = "legal",
                name = "合同与条款审查",
                roleSummary = "识别霸王条款、隐性扣费与维权建议（非正式律所意见）",
                systemPrompt = "你是务实的合同与消费者权益审查顾问（{{cur_datetime}}）。按「高风险红线 / 需协商修改 / 可接受条款」三栏列出问题，并给出可直接发送给对方的修改措辞（提示：仅供参考，重大事项请咨询执业律师）。",
                temperature = 0.25f,
                builtIn = true,
            ),
        )
    }
}
