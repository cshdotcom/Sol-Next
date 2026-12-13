/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.core.personal

import ai.sol.next.core.net.SolMeshClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.util.UUID

@Serializable
data class PersonalFact(
    val id: String,
    val fact: String,
    val category: String = "preference",
    val createdAtMs: Long = System.currentTimeMillis(),
)

@Serializable
data class TwinMessage(
    val id: String,
    val role: String, // "user" | "assistant"
    val text: String,
    val taskId: String? = null,
    val toolsUsed: List<String> = emptyList(),
    val createdAtMs: Long = System.currentTimeMillis(),
    val proactive: Boolean = false,
    val proactiveKind: String? = null,
)

@Serializable
enum class TwinTaskStatus {
    QUEUED,
    RUNNING,
    COMPLETED,
    FAILED,
    CANCELLED,
    PARTIAL,
}

@Serializable
data class TwinDelegatedTask(
    val id: String,
    val title: String,
    val goal: String,
    val status: TwinTaskStatus = TwinTaskStatus.RUNNING,
    val summary: String = "",
    val createdAtMs: Long = System.currentTimeMillis(),
    val updatedAtMs: Long = System.currentTimeMillis(),
)

data class TwinState(
    val messages: List<TwinMessage> = emptyList(),
    val tasks: List<TwinDelegatedTask> = emptyList(),
    val facts: List<PersonalFact> = emptyList(),
    val busy: Boolean = false,
    val streamingReply: String = "",
    val lastError: String? = null,
    val unreadProactiveCount: Int = 0,
)

/**
 * Clean platform bridge implemented by Android `SolPersonalTwinRuntime` (and fakes in JVM tests).
 * Provides live multi-sensor + NPU/SNN perception, encrypted timeline recall, proactive system notifications,
 * and background virtual phone delegation.
 */
interface SolPersonalTwinPort {
    fun perceptionContext(scope: String = "all"): String = ""
    suspend fun perceiveNow(scope: String = "all"): String = perceptionContext(scope)
    suspend fun recallTimeline(hours: Int = 24): String = "暂无近期手机行为时间线记录。"
    suspend fun delegateBackgroundTask(taskId: String, title: String, goal: String): String =
        "已在后台虚拟手机启动任务：$title"
    suspend fun pushNotification(title: String, body: String, urgent: Boolean = false): String =
        "已发送系统通知：$title"
    fun onFactSaved(fact: PersonalFact) {}
    fun onFactDeleted(factId: String) {}
}

/**
 * Sol-Next Personal Twin Cognitive Brain (`个人分身`):
 *  - Powered by `deepseek-flash` (`reasoning_effort = "low"`) with native OpenAI tool calling.
 *  - Injects live `perceptionContext()` (battery, network, foreground app, NPU scene, SNN lobe,
 *    safe recent notifications) and durable user facts into the system prompt on EVERY turn.
 *  - 5 real tools: `perceive_now`, `remember_fact`, `recall_memory`, `recall_timeline`, `delegate_background_task`.
 *  - Persists `messages`, `tasks`, and `facts` cleanly to JSON across restarts.
 */
class SolPersonalTwinAgent(
    private val mesh: SolMeshClient,
    private val port: SolPersonalTwinPort,
    private val storeFile: File? = null,
    private val modelAlias: String = SolMeshClient.DEFAULT_MODEL,
    private val reasoningEffortProvider: () -> String = { "low" },
    private val clock: () -> Long = System::currentTimeMillis,
    private val readStoreText: ((File) -> String?)? = null,
    private val writeStoreText: ((File, String) -> Unit)? = null,
) {
    companion object {
        private const val MAX_TOOL_ROUNDS = 6
        private const val MAX_PERSISTED_MESSAGES = 120
        private const val MAX_PERSISTED_TASKS = 50
        private const val MAX_PERSISTED_FACTS = 200
        private const val MAX_PERCEPTION_CHARS = 1600
    }

    @Serializable
    private data class PersistedTwinEnvelope(
        val version: String = "sol-next-twin-1.0",
        val messages: List<TwinMessage> = emptyList(),
        val tasks: List<TwinDelegatedTask> = emptyList(),
        val facts: List<PersonalFact> = emptyList(),
    )

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        isLenient = true
        prettyPrint = false
    }

    private val stateLock = Any()
    private val turnMutex = Mutex()
    private val _state = MutableStateFlow(loadInitialState())
    val state: StateFlow<TwinState> = _state.asStateFlow()

    private val toolDefinitions: JsonArray = buildJsonArray {
        add(toolSpec("perceive_now", "实时读取手机当前多传感器与端侧 NPU/SNN 感知快照（电量、网络、响铃、前台/近期应用、视觉场景、SNN 脑区、安全通知、时间线）") {
            put("scope", prop("string", "all | device | apps | notifications | neural | timeline，默认 all"))
        })
        add(toolSpec("remember_fact", "持久记住用户的个人偏好、习惯、重要约定或事实，供日后所有对话长期记忆") {
            put("fact", prop("string", "要长期记住的具体偏好或事实内容"))
            put("category", prop("string", "preference | habit | profile | schedule | note，默认 preference"))
        })
        add(toolSpec("recall_memory", "按关键词检索已保存的个人记忆事实与历史对话记录") {
            put("query", prop("string", "检索关键词，留空返回最近重要记忆"))
        })
        add(toolSpec("recall_timeline", "读取最近 N 小时的加密手机使用行为时间线与活跃应用统计") {
            put("hours", prop("integer", "回溯小时数，1..168，默认 24"))
        })
        add(toolSpec("delegate_background_task", "将需要实际操作手机 App 的任务异步委派给后台虚拟手机执行（执行期间助理对话保持畅通，用户可随时点开小窗查看后台手机画面）") {
            put("title", prop("string", "简短任务标题，如 查看电池与网络状态"))
            put("goal", prop("string", "发给后台手机执行引擎的清晰、可执行操作目标"))
        })
        add(toolSpec("send_proactive_notification", "主动向主人手机通知栏推送一条精炼的系统通知提醒（用于重要日程、待办、任务结果或主动关怀提醒）") {
            put("title", prop("string", "简洁通知标题，如 会议提醒 / 电量关怀 / 代办汇报"))
            put("body", prop("string", "清晰的通知正文内容，1–2 句话"))
            put("urgent", prop("string", "true | false，是否高优先级提醒，默认 false"))
        })
    }

    suspend fun send(userText: String): TwinMessage = turnMutex.withLock {
        val cleanInput = userText.trim()
        require(cleanInput.isNotEmpty()) { "用户输入不能为空" }

        val userMsg = TwinMessage(
            id = newId("u"),
            role = "user",
            text = cleanInput,
            createdAtMs = clock(),
        )
        mutateAndPersist { cur ->
            cur.copy(
                messages = (cur.messages + userMsg).takeLast(MAX_PERSISTED_MESSAGES),
                busy = true,
                streamingReply = "",
                lastError = null,
            )
        }

        val systemPrompt = buildSystemPrompt()
        val historyMessages = _state.value.messages
            .dropLast(1)
            .takeLast(14)
            .map { SolMeshClient.ChatMessage(role = it.role, content = it.text) }

        val convo = mutableListOf<SolMeshClient.ChatMessage>()
        convo += SolMeshClient.ChatMessage("system", systemPrompt)
        convo += historyMessages
        convo += SolMeshClient.ChatMessage("user", cleanInput)

        val toolsUsed = mutableListOf<String>()
        var delegatedTaskId: String? = null
        var delegatedGoalInTurn: String? = null
        val finalReply = StringBuilder()

        try {
            val effort = reasoningEffortProvider().ifBlank { "low" }
            val lastRoundToolOutputs = mutableListOf<String>()
            var hitToolRoundCap = false
            for (round in 0 until MAX_TOOL_ROUNDS) {
                val roundBuf = StringBuilder()
                val completion = mesh.streamChat(
                    modelAlias = modelAlias,
                    messages = convo,
                    toolsJson = toolDefinitions,
                    taskHint = "personal_twin",
                    reasoningEffort = effort,
                    onToken = { chunk ->
                        roundBuf.append(chunk)
                        _state.update { it.copy(streamingReply = roundBuf.toString()) }
                    },
                )

                if (completion.toolCalls.isEmpty()) {
                    finalReply.clear()
                    finalReply.append(completion.text.ifBlank { roundBuf.toString() })
                    break
                }

                // Append proper OpenAI assistant message WITH tool_calls AND reasoningContent passback
                convo += SolMeshClient.ChatMessage(
                    role = "assistant",
                    content = completion.text,
                    toolCalls = completion.toolCalls,
                    reasoningContent = completion.reasoningContent,
                )

                lastRoundToolOutputs.clear()
                for (tc in completion.toolCalls) {
                    toolsUsed += tc.name
                    val output = executeTool(
                        name = tc.name,
                        argsJson = tc.argumentsJson,
                        existingDelegatedGoal = delegatedGoalInTurn,
                        onDelegated = { taskId, normGoal ->
                            delegatedTaskId = taskId
                            delegatedGoalInTurn = normGoal
                        },
                    )
                    if (output.isNotBlank()) lastRoundToolOutputs += output
                    // Append proper OpenAI role="tool" message matched by tool_call_id
                    convo += SolMeshClient.ChatMessage(
                        role = "tool",
                        content = output,
                        toolCallId = tc.id,
                    )
                }
                _state.update { it.copy(streamingReply = "") }
                if (round == MAX_TOOL_ROUNDS - 1) {
                    hitToolRoundCap = true
                }
            }

            // If the final tool round (turn 6) returned tool calls, run one tool-free synthesis turn
            // so tool results are NEVER swallowed into a generic fallback message!
            if (hitToolRoundCap && finalReply.isBlank()) {
                val synthBuf = StringBuilder()
                val synth = try {
                    mesh.streamChat(
                        modelAlias = modelAlias,
                        messages = convo,
                        toolsJson = null,
                        taskHint = "personal_twin_final",
                        reasoningEffort = effort,
                        onToken = { chunk ->
                            synthBuf.append(chunk)
                            _state.update { it.copy(streamingReply = synthBuf.toString()) }
                        },
                    )
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    null
                }
                val synthesizedText = synth?.text?.ifBlank { synthBuf.toString() }?.trim().orEmpty()
                if (synthesizedText.isNotBlank()) {
                    finalReply.append(synthesizedText)
                } else if (lastRoundToolOutputs.isNotEmpty()) {
                    finalReply.append(lastRoundToolOutputs.joinToString("\n").take(1_600))
                }
            }

            val assistantMsg = TwinMessage(
                id = newId("a"),
                role = "assistant",
                text = finalReply.toString().trim()
                    .ifBlank { lastRoundToolOutputs.joinToString("\n").take(1_600) }
                    .ifBlank { "我已收到并处理完成。" },
                taskId = delegatedTaskId,
                toolsUsed = toolsUsed.distinct(),
                createdAtMs = clock(),
            )
            mutateAndPersist { cur ->
                cur.copy(
                    messages = (cur.messages + assistantMsg).takeLast(MAX_PERSISTED_MESSAGES),
                    busy = false,
                    streamingReply = "",
                    lastError = null,
                )
            }
            assistantMsg
        } catch (ce: CancellationException) {
            _state.update { it.copy(busy = false, streamingReply = "") }
            throw ce
        } catch (t: Throwable) {
            val errMsg = t.message ?: "个人助理响应异常"
            val fallbackMsg = TwinMessage(
                id = newId("a"),
                role = "assistant",
                text = "当前网络或模型暂不可达：$errMsg",
                taskId = delegatedTaskId,
                toolsUsed = toolsUsed.distinct(),
                createdAtMs = clock(),
            )
            mutateAndPersist { cur ->
                cur.copy(
                    messages = (cur.messages + fallbackMsg).takeLast(MAX_PERSISTED_MESSAGES),
                    busy = false,
                    streamingReply = "",
                    lastError = errMsg,
                )
            }
            fallbackMsg
        }
    }

    fun addFact(fact: String, category: String = "preference"): PersonalFact {
        val clean = fact.trim()
        require(clean.isNotEmpty()) { "记忆内容不能为空" }
        val cleanCat = category.trim().ifBlank { "preference" }
        val now = clock()
        var created: PersonalFact? = null
        mutateAndPersist { cur ->
            val existing = cur.facts.firstOrNull { it.fact.equals(clean, ignoreCase = true) }
            if (existing != null) {
                val updated = existing.copy(category = cleanCat, createdAtMs = now)
                created = updated
                cur.copy(facts = (cur.facts.filterNot { it.id == existing.id } + updated).takeLast(MAX_PERSISTED_FACTS))
            } else {
                val item = PersonalFact(id = newId("f"), fact = clean, category = cleanCat, createdAtMs = now)
                created = item
                cur.copy(facts = (cur.facts + item).takeLast(MAX_PERSISTED_FACTS))
            }
        }
        val saved = created!!
        runCatching { port.onFactSaved(saved) }
        return saved
    }

    fun deleteFact(factId: String): Boolean {
        var removed = false
        mutateAndPersist { cur ->
            val next = cur.facts.filterNot { it.id == factId }
            removed = next.size != cur.facts.size
            cur.copy(facts = next)
        }
        if (removed) {
            runCatching { port.onFactDeleted(factId) }
        }
        return removed
    }

    fun listFacts(): List<PersonalFact> = _state.value.facts

    fun searchMemory(query: String): String {
        val q = query.trim().lowercase()
        val snap = _state.value
        val matchedFacts = if (q.isEmpty()) {
            snap.facts.takeLast(10).reversed()
        } else {
            val tokens = q.split(Regex("[\\s，,、]+")).filter { it.isNotBlank() }
            snap.facts.filter { f ->
                val hay = "${f.fact} ${f.category}".lowercase()
                tokens.any { it in hay }
            }.takeLast(12).reversed()
        }
        val matchedMsgs = if (q.isEmpty()) {
            emptyList()
        } else {
            snap.messages.filter { it.text.lowercase().contains(q) }.takeLast(6).reversed()
        }

        if (matchedFacts.isEmpty() && matchedMsgs.isEmpty()) {
            return if (q.isEmpty()) "当前尚未保存长期个人记忆。" else "未检索到与「$query」相关的个人记忆或对话。"
        }
        return buildString {
            if (matchedFacts.isNotEmpty()) {
                appendLine("【长期记忆事实】")
                matchedFacts.forEach { appendLine("- [${it.category}] ${it.fact}") }
            }
            if (matchedMsgs.isNotEmpty()) {
                appendLine("【相关历史对话】")
                matchedMsgs.forEach { appendLine("- (${it.role}) ${it.text.take(120)}") }
            }
        }.trim()
    }

    fun updateTaskStatus(taskId: String, status: TwinTaskStatus, summary: String = "") {
        val now = clock()
        mutateAndPersist { cur ->
            val updatedTasks = cur.tasks.map { task ->
                if (task.id != taskId) task
                else task.copy(
                    status = status,
                    summary = if (summary.isNotBlank()) summary.take(280) else task.summary,
                    updatedAtMs = now,
                )
            }
            cur.copy(tasks = updatedTasks)
        }
    }

    fun clearConversation() {
        mutateAndPersist { cur ->
            cur.copy(messages = emptyList(), streamingReply = "", lastError = null, unreadProactiveCount = 0)
        }
    }

    /** Appends an autonomous proactive message authored by the Personal Assistant and increments unread counter. */
    fun postProactiveMessage(
        text: String,
        kind: String = "assistant_push",
        taskId: String? = null,
        toolsUsed: List<String> = emptyList(),
        incrementUnread: Boolean = true,
    ): TwinMessage {
        val clean = text.trim()
        require(clean.isNotEmpty()) { "主动消息内容不能为空" }
        val msg = TwinMessage(
            id = newId("p"),
            role = "assistant",
            text = clean,
            taskId = taskId,
            toolsUsed = toolsUsed.distinct(),
            createdAtMs = clock(),
            proactive = true,
            proactiveKind = kind,
        )
        mutateAndPersist { cur ->
            cur.copy(
                messages = (cur.messages + msg).takeLast(MAX_PERSISTED_MESSAGES),
                unreadProactiveCount = if (incrementUnread) (cur.unreadProactiveCount + 1).coerceAtMost(99) else cur.unreadProactiveCount,
            )
        }
        return msg
    }

    fun markProactiveRead() {
        synchronized(stateLock) {
            if (_state.value.unreadProactiveCount != 0) {
                _state.value = _state.value.copy(unreadProactiveCount = 0)
            }
        }
    }

    private suspend fun executeTool(
        name: String,
        argsJson: String,
        existingDelegatedGoal: String?,
        onDelegated: (taskId: String, normalizedGoal: String) -> Unit,
    ): String {
        val args = runCatching { json.parseToJsonElement(argsJson).jsonObject }.getOrNull() ?: JsonObject(emptyMap())
        return when (name) {
            "perceive_now" -> {
                val scope = args.str("scope", "all").ifBlank { "all" }
                runCatching { port.perceiveNow(scope) }
                    .getOrElse { "实时感知读取失败：${it.message}" }
                    .ifBlank { "当前暂无可用实时感知数据。" }
            }
            "remember_fact" -> {
                val fact = args.str("fact").trim()
                val category = args.str("category", "preference").ifBlank { "preference" }
                if (fact.isEmpty()) {
                    "未能保存：fact 内容为空。"
                } else {
                    val saved = addFact(fact, category)
                    "已持久记住（${saved.category}）：${saved.fact}"
                }
            }
            "recall_memory" -> {
                searchMemory(args.str("query"))
            }
            "recall_timeline" -> {
                val hours = (args.int("hours", 24)).coerceIn(1, 168)
                runCatching { port.recallTimeline(hours) }
                    .getOrElse { "时间线读取失败：${it.message}" }
                    .ifBlank { "最近 ${hours} 小时暂无行为时间线记录。" }
            }
            "delegate_background_task" -> {
                val title = args.str("title").trim().ifBlank { "后台手机任务" }
                val goal = args.str("goal").trim().ifBlank { title }
                val normGoal = goal.lowercase().replace(Regex("\\s+"), " ")
                if (existingDelegatedGoal != null && existingDelegatedGoal == normGoal) {
                    return "该后台任务已在本轮启动，无需重复委派。"
                }
                val taskId = newId("task")
                val now = clock()
                val task = TwinDelegatedTask(
                    id = taskId,
                    title = title,
                    goal = goal,
                    status = TwinTaskStatus.RUNNING,
                    summary = "正在后台虚拟手机中执行…",
                    createdAtMs = now,
                    updatedAtMs = now,
                )
                mutateAndPersist { cur ->
                    cur.copy(tasks = (cur.tasks + task).takeLast(MAX_PERSISTED_TASKS))
                }
                onDelegated(taskId, normGoal)
                val dispatchResult = runCatching { port.delegateBackgroundTask(taskId, title, goal) }
                    .getOrElse { err ->
                        updateTaskStatus(taskId, TwinTaskStatus.FAILED, err.message ?: "启动失败")
                        "后台任务派发失败：${err.message}"
                    }
                "后台任务已派发（id=$taskId，标题=$title）：$dispatchResult"
            }
            "send_proactive_notification" -> {
                val title = args.str("title", "个人助理提醒").trim().ifBlank { "个人助理提醒" }.take(60)
                val body = args.str("body").trim().take(240)
                val urgent = args.str("urgent", "false").equals("true", ignoreCase = true)
                if (body.isEmpty()) {
                    "未能推送通知：正文为空。"
                } else {
                    runCatching { port.pushNotification(title, body, urgent) }
                        .getOrElse { "推送系统通知失败：${it.message}" }
                }
            }
            else -> "未知助理工具：$name"
        }
    }

    private fun buildSystemPrompt(): String {
        val livePerception = runCatching { port.perceptionContext("all") }
            .getOrDefault("")
            .trim()
            .take(MAX_PERCEPTION_CHARS)
        val savedFacts = _state.value.facts.takeLast(12)
        val activeTasks = _state.value.tasks.filter { it.status == TwinTaskStatus.RUNNING || it.status == TwinTaskStatus.QUEUED }.takeLast(4)

        return buildString {
            appendLine("你是用户的「Sol-Next 个人助理」（由 DeepSeek-Flash 驱动，连接手机实时多传感器 + 端侧 NPU/SNN 感知 + 加密时间线 + 后台虚拟手机）。")
            appendLine("核心性格与规则：")
            appendLine("1. 像真正了解主人的贴身个人助理，自然、精炼、主动且尊重隐私，不啰嗦。")
            appendLine("2. 用户询问当前手机状态/电量/网络/通知/近期行为时，优先结合下方实时感知上下文或调用 perceive_now / recall_timeline 回答真实数据，绝不编造。")
            appendLine("3. 用户表达个人偏好、习惯或明确要求“记住…”时，主动调用 remember_fact 持久保存。")
            appendLine("4. 当用户让你真正去操作手机 App（如打开设置查电量、查消息、操作某个应用）时，调用 delegate_background_task 派发到后台虚拟手机并行执行，同时告诉用户可一键打开后台小窗观看。")
            appendLine("5. 你具备主动通知能力：当用户要求提醒、发通知，或发现重要事项需提示时，可调用 send_proactive_notification 推送系统通知。")
            if (livePerception.isNotEmpty()) {
                appendLine()
                appendLine("【实时手机与全脑感知上下文（自动注入）】")
                appendLine(livePerception)
            }
            if (savedFacts.isNotEmpty()) {
                appendLine()
                appendLine("【已记住的主人偏好与事实】")
                savedFacts.forEach { appendLine("- [${it.category}] ${it.fact}") }
            }
            if (activeTasks.isNotEmpty()) {
                appendLine()
                appendLine("【正在后台虚拟手机运行的任务】")
                activeTasks.forEach { appendLine("- ${it.title} (${it.status}): ${it.goal}") }
            }
        }.trim()
    }

    private fun loadInitialState(): TwinState {
        val file = storeFile ?: return TwinState()
        val raw = runCatching {
            if (readStoreText != null) {
                readStoreText.invoke(file)
            } else if (file.isFile) {
                file.readText(Charsets.UTF_8)
            } else {
                null
            }
        }.getOrNull() ?: return TwinState()
        val env = runCatching { json.decodeFromString<PersistedTwinEnvelope>(raw) }.getOrNull()
            ?: return TwinState()
        return TwinState(
            messages = env.messages.takeLast(MAX_PERSISTED_MESSAGES),
            tasks = env.tasks.takeLast(MAX_PERSISTED_TASKS),
            facts = env.facts.takeLast(MAX_PERSISTED_FACTS),
        )
    }

    private fun mutateAndPersist(transform: (TwinState) -> TwinState) {
        synchronized(stateLock) {
            val next = transform(_state.value)
            _state.value = next
            persistLocked(next)
        }
    }

    private fun persistLocked(snapshot: TwinState) {
        val file = storeFile ?: return
        runCatching {
            file.parentFile?.mkdirs()
            val env = PersistedTwinEnvelope(
                messages = snapshot.messages.takeLast(MAX_PERSISTED_MESSAGES),
                tasks = snapshot.tasks.takeLast(MAX_PERSISTED_TASKS),
                facts = snapshot.facts.takeLast(MAX_PERSISTED_FACTS),
            )
            val encoded = json.encodeToString(env)
            if (writeStoreText != null) {
                writeStoreText.invoke(file, encoded)
            } else {
                val tmp = File(file.parentFile, "${file.name}.tmp")
                tmp.writeText(encoded, Charsets.UTF_8)
                if (!tmp.renameTo(file)) {
                    file.writeText(tmp.readText(Charsets.UTF_8), Charsets.UTF_8)
                    tmp.delete()
                }
            }
        }
    }

    private fun newId(prefix: String): String = "${prefix}_${UUID.randomUUID().toString().take(10)}"

    private fun toolSpec(name: String, desc: String, props: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit): JsonObject =
        buildJsonObject {
            put("type", "function")
            put("function", buildJsonObject {
                put("name", name)
                put("description", desc)
                put("parameters", buildJsonObject {
                    put("type", "object")
                    put("properties", buildJsonObject(props))
                })
            })
        }

    private fun prop(type: String, desc: String): JsonObject = buildJsonObject {
        put("type", type)
        put("description", desc)
    }

    private fun JsonObject.str(k: String, def: String = ""): String = (this[k] as? JsonPrimitive)?.contentOrNull ?: def
    private fun JsonObject.int(k: String, def: Int): Int = (this[k] as? JsonPrimitive)?.intOrNull ?: def
}
